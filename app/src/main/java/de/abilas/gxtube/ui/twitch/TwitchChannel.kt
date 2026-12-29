package de.abilas.gxtube.ui.twitch

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.lazy.staggeredgrid.LazyVerticalStaggeredGrid
import androidx.compose.foundation.lazy.staggeredgrid.StaggeredGridCells
import androidx.compose.foundation.lazy.staggeredgrid.StaggeredGridItemSpan
import androidx.compose.foundation.lazy.staggeredgrid.items
import androidx.compose.foundation.pager.HorizontalPager
import androidx.compose.foundation.pager.rememberPagerState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Share
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.PrimaryScrollableTabRow
import androidx.compose.material3.Tab
import androidx.compose.material3.TabRowDefaults
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.nestedscroll.nestedScroll
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.LinkAnnotation
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.TextLinkStyles
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextDecoration
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.text.withLink
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import androidx.lifecycle.viewmodel.compose.viewModel
import coil3.compose.AsyncImage
import de.abilas.gxtube.data.VideoItem
import de.abilas.gxtube.twitch.ClipPeriod
import de.abilas.gxtube.twitch.TwitchAbout
import de.abilas.gxtube.twitch.TwitchApi
import de.abilas.gxtube.twitch.TwitchChannel
import de.abilas.gxtube.twitch.TwitchPanel
import de.abilas.gxtube.twitch.TwitchScheduleItem
import de.abilas.gxtube.twitch.TwitchVideoType
import de.abilas.gxtube.twitch.twitchErrorText
import de.abilas.gxtube.ui.LocalNav
import de.abilas.gxtube.ui.components.Avatar
import de.abilas.gxtube.ui.components.BackTopBar
import de.abilas.gxtube.ui.components.Chip
import de.abilas.gxtube.ui.components.ErrorBox
import de.abilas.gxtube.ui.components.LoadMoreEffect
import de.abilas.gxtube.ui.components.LoadingBox
import de.abilas.gxtube.ui.components.StreamCard
import de.abilas.gxtube.ui.components.TwitchLiveRed
import de.abilas.gxtube.ui.components.VideoRow
import de.abilas.gxtube.ui.components.VideoRowPlaceholder
import de.abilas.gxtube.ui.components.rememberCollapsingHeader
import de.abilas.gxtube.ui.components.shimmer
import de.abilas.gxtube.ui.shareText
import de.abilas.gxtube.ui.theme.Yt
import de.abilas.gxtube.util.Fmt
import de.abilas.gxtube.util.catching
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale

class TwitchChannelViewModel(private val login: String) : ViewModel() {
    var channel by mutableStateOf<TwitchChannel?>(null)
        private set
    var selected by mutableIntStateOf(0)

    /** Filter der Videos wie auf twitch.tv (Alle, Übertragungen, Highlights, Uploads). */
    var videoType by mutableStateOf(TwitchVideoType.ALL)
    private val videoLists = mutableMapOf<TwitchVideoType, TwitchList>()

    var about by mutableStateOf<TwitchAbout?>(null)
        private set
    var aboutError by mutableStateOf<String?>(null)
        private set

    var period by mutableStateOf(ClipPeriod.WEEK)
        private set
    var clips by mutableStateOf<List<VideoItem>?>(null)
        private set
    var clipsError by mutableStateOf<String?>(null)
        private set
    private var clipsJob: Job? = null

    init {
        load()
        loadAbout()
    }

    /** Videos eines Filters (neu) laden; bei "Alle" kommt der Kanal mit laufendem Stream gleich mit (eine Abfrage). */
    fun load(type: TwitchVideoType = TwitchVideoType.ALL) {
        // Immer dieselbe Liste: eine neue bekäme die Oberfläche nicht mit
        val list = videoLists.getOrPut(type) { TwitchList(viewModelScope) }
        if (type == TwitchVideoType.ALL) {
            list.start(
                first = {
                    val p = TwitchApi.channelPage(login)
                    channel = p.channel
                    p.videos.items to p.videos.next
                },
                more = { cursor -> TwitchApi.channelPage(login, cursor).videos.let { it.items to it.next } },
            )
        } else {
            list.start(
                first = { TwitchApi.channelVideos(login, type).let { it.items to it.next } },
                more = { cursor -> TwitchApi.channelVideos(login, type, cursor).let { it.items to it.next } },
            )
        }
    }

    fun videos(type: TwitchVideoType): TwitchList {
        if (type !in videoLists) load(type)
        return videoLists.getValue(type)
    }

    fun loadAbout() {
        aboutError = null
        viewModelScope.launch {
            catching { TwitchApi.about(login) }
                .onSuccess { about = it }
                .onFailure { aboutError = twitchErrorText(it) }
        }
    }

    fun loadClips(p: ClipPeriod = period) {
        period = p
        clips = null
        clipsError = null
        clipsJob?.cancel()
        clipsJob = viewModelScope.launch {
            catching { TwitchApi.clips(login, p) }
                .onSuccess { clips = it }
                .onFailure { clipsError = twitchErrorText(it) }
        }
    }
}

private val TABS = listOf("Videos", "Clips", "Zeitplan", "Über")

@Composable
fun TwitchChannelScreen(login: String) {
    val vm: TwitchChannelViewModel = viewModel(key = "twitch-channel-$login") { TwitchChannelViewModel(login) }
    val context = LocalContext.current
    val c = vm.channel
    val all = vm.videos(TwitchVideoType.ALL)

    Column(Modifier.fillMaxSize()) {
        BackTopBar(c?.name ?: login) {
            IconButton(onClick = { shareText(context, "https://www.twitch.tv/$login") }) {
                Icon(Icons.Outlined.Share, "Teilen", tint = Yt.colors.text)
            }
        }
        if (c == null) {
            if (all.error != null) ErrorBox(all.error.orEmpty(), onRetry = { vm.load() }) else LoadingBox(Modifier.padding(top = 80.dp))
            return@Column
        }
        val pager = rememberPagerState(initialPage = vm.selected) { TABS.size }
        val scope = rememberCoroutineScope()
        val header = rememberCollapsingHeader()
        LaunchedEffect(pager) {
            snapshotFlow { pager.currentPage }.collect { i ->
                vm.selected = i
                if (i == 1 && vm.clips == null && vm.clipsError == null) vm.loadClips()
            }
        }
        Column(
            Modifier
                .fillMaxSize()
                .nestedScroll(header.connection),
        ) {
            Column(header.modifier) { ChannelHead(c, vm.about, login) }
            PrimaryScrollableTabRow(
                selectedTabIndex = pager.currentPage,
                containerColor = Yt.colors.background,
                contentColor = Yt.colors.text,
                edgePadding = 8.dp,
                indicator = {
                    TabRowDefaults.PrimaryIndicator(
                        Modifier.tabIndicatorOffset(pager.currentPage, matchContentSize = true),
                        width = Dp.Unspecified,
                        color = TwitchPurple,
                    )
                },
                divider = { HorizontalDivider(color = Yt.colors.divider) },
            ) {
                TABS.forEachIndexed { i, t ->
                    Tab(
                        selected = i == pager.currentPage,
                        onClick = { scope.launch { pager.animateScrollToPage(i) } },
                        selectedContentColor = Yt.colors.text,
                        unselectedContentColor = Yt.colors.textSecondary,
                        text = { Text(t, fontSize = 15.sp, fontWeight = FontWeight.Medium) },
                    )
                }
            }
            HorizontalPager(
                state = pager,
                modifier = Modifier
                    .weight(1f)
                    .fillMaxWidth(),
            ) { page ->
                when (page) {
                    0 -> VideosPage(vm, c)
                    1 -> ClipsPage(vm)
                    2 -> SchedulePage(vm)
                    else -> AboutPage(vm)
                }
            }
        }
    }
}

// ------------------------------------------------------------ Kopf

@Composable
private fun ChannelHead(c: TwitchChannel, about: TwitchAbout?, login: String) {
    val nav = LocalNav.current
    if (c.banner != null) {
        AsyncImage(
            model = c.banner,
            contentDescription = null,
            contentScale = ContentScale.Crop,
            modifier = Modifier
                .padding(horizontal = 16.dp, vertical = 8.dp)
                .fillMaxWidth()
                .aspectRatio(6.2f)
                .clip(RoundedCornerShape(12.dp))
                .background(Yt.colors.chip),
        )
    }
    Column(Modifier.padding(horizontal = 16.dp, vertical = 8.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Box {
                Avatar(
                    c.avatar,
                    c.name,
                    72.dp,
                    if (c.live != null) Modifier.border(3.dp, TwitchLiveRed, CircleShape) else Modifier,
                )
                if (c.live != null) {
                    Text(
                        "LIVE",
                        color = Color.White,
                        fontSize = 10.sp,
                        fontWeight = FontWeight.Bold,
                        modifier = Modifier
                            .align(Alignment.BottomCenter)
                            .clip(RoundedCornerShape(4.dp))
                            .background(TwitchLiveRed)
                            .padding(horizontal = 4.dp),
                    )
                }
            }
            Spacer(Modifier.width(16.dp))
            Column(Modifier.weight(1f)) {
                Text(c.name, color = Yt.colors.text, fontSize = 22.sp, fontWeight = FontWeight.Bold, maxLines = 1, overflow = TextOverflow.Ellipsis)
                Text(
                    Fmt.joinDot("twitch.tv/$login", c.followers.takeIf { it >= 0 }?.let { "${Fmt.count(it)} Follower" }),
                    color = Yt.colors.textSecondary,
                    fontSize = 13.sp,
                )
                statusLine(c, about)?.let { s ->
                    Text(s, color = if (c.live != null) TwitchLiveRed else Yt.colors.textSecondary, fontSize = 13.sp, maxLines = 2)
                }
            }
        }
        Spacer(Modifier.height(12.dp))
        Row(verticalAlignment = Alignment.CenterVertically) {
            FollowButton(login, c.userId, c.name, c.avatar)
            Spacer(Modifier.width(8.dp))
            FavoriteButton(login, c.userId, c.name, c.avatar)
        }
    }
    c.live?.let { live ->
        Spacer(Modifier.height(4.dp))
        StreamCard(live, onClick = { nav.openVideo(live) })
    }
}

/** "Live: Minecraft" bzw. "Zuletzt live vor 2 Tagen · Nächster Stream: Di., 9. Dez., 18:00". */
private fun statusLine(c: TwitchChannel, about: TwitchAbout?): String? {
    c.live?.let { return "Live" + (it.game?.let { g -> ": $g" } ?: "") }
    val last = about?.lastLive?.let { "Zuletzt live " + Fmt.ago(it.startedAt) }
    val next = about?.schedule?.firstOrNull { !it.cancelled && it.start > System.currentTimeMillis() }?.let { "Nächster Stream: " + dayLabel(it.start) + ", " + time(it.start) }
    return Fmt.joinDot(last, next).ifBlank { null }
}

// ------------------------------------------------------------ Videos und Clips

@Composable
private fun VideosPage(vm: TwitchChannelViewModel, c: TwitchChannel) {
    val nav = LocalNav.current
    val list = vm.videos(vm.videoType)
    val state = rememberSaveable(vm.videoType, saver = androidx.compose.foundation.lazy.LazyListState.Saver) {
        androidx.compose.foundation.lazy.LazyListState()
    }
    LoadMoreEffect(state, enabled = list.next != null) { list.loadMore() }
    LazyColumn(state = state, contentPadding = PaddingValues(bottom = 80.dp), modifier = Modifier.fillMaxSize()) {
        item(key = "types") {
            Row(
                Modifier
                    .fillMaxWidth()
                    .horizontalScroll(rememberScrollState())
                    .padding(horizontal = 12.dp, vertical = 10.dp),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                TwitchVideoType.entries.forEach { t -> Chip(t.label, vm.videoType == t, { vm.videoType = t }) }
            }
        }
        when {
            list.items.isEmpty() && list.loading -> items(6, key = { "ph-$it" }) { VideoRowPlaceholder() }
            list.items.isEmpty() && list.error != null -> item(key = "error") { ErrorBox(list.error.orEmpty(), onRetry = { vm.load(vm.videoType) }) }
            list.items.isEmpty() -> item(key = "empty") {
                ErrorBox(
                    when (vm.videoType) {
                        TwitchVideoType.ALL -> if (c.live == null) "Keine Videos (Twitch löscht vergangene Streams meist nach einigen Tagen)" else "Noch keine Videos"
                        TwitchVideoType.ARCHIVE -> "Keine vergangenen Übertragungen"
                        TwitchVideoType.HIGHLIGHT -> "Keine Highlights"
                        TwitchVideoType.UPLOAD -> "Keine hochgeladenen Videos"
                    },
                    onRetry = null,
                )
            }
        }
        items(list.items, key = { it.id }) { v -> VideoRow(v, onClick = { nav.openVideo(v) }, showChannel = false) }
        if (list.items.isNotEmpty() && list.loading) item(key = "more") { LoadingBox() }
    }
}

@Composable
private fun ClipsPage(vm: TwitchChannelViewModel) {
    val nav = LocalNav.current
    LazyColumn(contentPadding = PaddingValues(bottom = 80.dp), modifier = Modifier.fillMaxSize()) {
        item(key = "periods") {
            Row(
                Modifier
                    .fillMaxWidth()
                    .horizontalScroll(rememberScrollState())
                    .padding(horizontal = 12.dp, vertical = 10.dp),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                ClipPeriod.entries.forEach { p -> Chip(p.label, vm.period == p, { vm.loadClips(p) }) }
            }
        }
        val list = vm.clips
        when {
            vm.clipsError != null -> item(key = "error") { ErrorBox(vm.clipsError.orEmpty(), onRetry = { vm.loadClips() }) }
            list == null -> items(6, key = { "ph-$it" }) { VideoRowPlaceholder() }
            list.isEmpty() -> item(key = "empty") { ErrorBox("Keine Clips in diesem Zeitraum", onRetry = null) }
            else -> items(list, key = { it.id }) { v -> VideoRow(v, onClick = { nav.openVideo(v) }, showChannel = false) }
        }
    }
}

// ------------------------------------------------------------ Zeitplan

@Composable
private fun SchedulePage(vm: TwitchChannelViewModel) {
    val nav = LocalNav.current
    val a = vm.about
    LazyColumn(contentPadding = PaddingValues(top = 8.dp, bottom = 80.dp), modifier = Modifier.fillMaxSize()) {
        when {
            a == null && vm.aboutError != null -> item(key = "error") { ErrorBox(vm.aboutError.orEmpty(), onRetry = { vm.loadAbout() }) }
            a == null -> items(4, key = { "ph-$it" }) { ScheduleRowPlaceholder() }
            a.schedule.isEmpty() -> item(key = "empty") {
                ErrorBox(
                    "Kein Zeitplan eingetragen" +
                        (a.lastLive?.takeIf { vm.channel?.live == null }?.let { "\nZuletzt live " + Fmt.ago(it.startedAt) } ?: ""),
                    onRetry = null,
                )
            }
            else -> items(a.schedule, key = { it.id.ifEmpty { it.start.toString() } }) { s ->
                ScheduleRow(s, onCategory = { g -> nav.openTwitchCategory(g) })
            }
        }
    }
}

@Composable
private fun ScheduleRow(s: TwitchScheduleItem, onCategory: (String) -> Unit) {
    val start = zoned(s.start)
    Row(
        Modifier
            .fillMaxWidth()
            .padding(horizontal = 16.dp, vertical = 10.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(
            Modifier
                .width(56.dp)
                .clip(RoundedCornerShape(10.dp))
                .background(if (s.cancelled) Yt.colors.chip else TwitchPurple.copy(alpha = 0.16f))
                .padding(vertical = 6.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
        ) {
            Text(WEEKDAY.format(start), color = Yt.colors.textSecondary, fontSize = 12.sp)
            Text(start.dayOfMonth.toString(), color = Yt.colors.text, fontSize = 20.sp, fontWeight = FontWeight.Bold)
        }
        Spacer(Modifier.width(14.dp))
        Column(Modifier.weight(1f)) {
            Text(
                s.title.ifBlank { "Stream" },
                color = Yt.colors.text,
                fontSize = 15.sp,
                fontWeight = FontWeight.Medium,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
                textDecoration = if (s.cancelled) TextDecoration.LineThrough else null,
            )
            Text(
                Fmt.joinDot(dayLabel(s.start), time(s.start) + (s.end?.let { "–" + time(it) } ?: "")),
                color = Yt.colors.textSecondary,
                fontSize = 13.sp,
            )
            Row(verticalAlignment = Alignment.CenterVertically) {
                if (s.cancelled) {
                    Text("Abgesagt", color = TwitchLiveRed, fontSize = 13.sp, fontWeight = FontWeight.Medium)
                    if (s.category != null) Text(" · ", color = Yt.colors.textSecondary, fontSize = 13.sp)
                }
                s.category?.let { g ->
                    Text(
                        g.displayName,
                        color = Yt.colors.link,
                        fontSize = 13.sp,
                        modifier = Modifier.clickable { onCategory(g.name) },
                    )
                }
            }
        }
    }
}

@Composable
private fun ScheduleRowPlaceholder() {
    Row(
        Modifier
            .fillMaxWidth()
            .padding(horizontal = 16.dp, vertical = 10.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Spacer(
            Modifier
                .size(56.dp)
                .shimmer(RoundedCornerShape(10.dp)),
        )
        Spacer(Modifier.width(14.dp))
        Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Spacer(
                Modifier
                    .fillMaxWidth(0.7f)
                    .height(14.dp)
                    .shimmer(),
            )
            Spacer(
                Modifier
                    .fillMaxWidth(0.4f)
                    .height(12.dp)
                    .shimmer(),
            )
        }
    }
}

// ------------------------------------------------------------ Über

@Composable
private fun AboutPage(vm: TwitchChannelViewModel) {
    val a = vm.about
    val link = Yt.colors.link
    LazyVerticalStaggeredGrid(
        columns = StaggeredGridCells.Adaptive(320.dp),
        contentPadding = PaddingValues(start = 12.dp, end = 12.dp, top = 12.dp, bottom = 80.dp),
        horizontalArrangement = Arrangement.spacedBy(12.dp),
        verticalItemSpacing = 12.dp,
        modifier = Modifier.fillMaxSize(),
    ) {
        when {
            a == null && vm.aboutError != null -> item(key = "error", span = StaggeredGridItemSpan.FullLine) {
                ErrorBox(vm.aboutError.orEmpty(), onRetry = { vm.loadAbout() })
            }
            a == null -> item(key = "loading", span = StaggeredGridItemSpan.FullLine) { LoadingBox() }
            else -> {
                // Läuft gerade ein Stream, ist "zuletzt live" eben dieser – dann nicht zeigen
                val lastLive = a.lastLive.takeIf { vm.channel?.live == null }
                if (a.description.isNotBlank() || lastLive != null) {
                    item(key = "bio", span = StaggeredGridItemSpan.FullLine) {
                        Column(Modifier.padding(horizontal = 4.dp)) {
                            if (a.description.isNotBlank()) {
                                Text(linkified(a.description, link), color = Yt.colors.text, fontSize = 14.sp, lineHeight = 20.sp)
                            }
                            lastLive?.let { l ->
                                Spacer(Modifier.height(8.dp))
                                Text(
                                    Fmt.joinDot("Zuletzt live " + Fmt.ago(l.startedAt), l.game?.displayName),
                                    color = Yt.colors.textSecondary,
                                    fontSize = 13.sp,
                                )
                            }
                        }
                    }
                }
                if (a.panels.isEmpty()) {
                    item(key = "no-panels", span = StaggeredGridItemSpan.FullLine) {
                        Text(
                            "Dieser Kanal hat keine Infos eingetragen.",
                            color = Yt.colors.textSecondary,
                            fontSize = 14.sp,
                            modifier = Modifier.padding(4.dp),
                        )
                    }
                }
                items(a.panels, key = { "panel-" + it.id }) { p -> PanelCard(p) }
            }
        }
    }
}

/** Ein Panel wie unter dem Stream auf twitch.tv; Bild mit Link öffnet ihn im Browser. */
@Composable
private fun PanelCard(p: TwitchPanel) {
    val uri = LocalUriHandler.current
    val link = Yt.colors.link
    Column(
        Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(12.dp))
            .background(Yt.colors.card),
    ) {
        if (p.image != null) {
            AsyncImage(
                model = p.image,
                contentDescription = p.title.ifBlank { null },
                contentScale = ContentScale.FillWidth,
                modifier = Modifier
                    .fillMaxWidth()
                    .then(if (p.link != null) Modifier.clickable { runCatching { uri.openUri(p.link) } } else Modifier),
            )
        }
        if (p.title.isNotBlank() || p.text.isNotBlank()) {
            Column(Modifier.padding(12.dp)) {
                if (p.title.isNotBlank()) {
                    Text(
                        p.title,
                        color = Yt.colors.text,
                        fontSize = 15.sp,
                        fontWeight = FontWeight.SemiBold,
                        modifier = if (p.link != null && p.image == null) Modifier.clickable { runCatching { uri.openUri(p.link) } } else Modifier,
                    )
                }
                if (p.text.isNotBlank()) {
                    Spacer(Modifier.height(4.dp))
                    Text(linkified(p.text, link), color = Yt.colors.textSecondary, fontSize = 13.sp, lineHeight = 18.sp)
                }
            }
        }
    }
}

// ------------------------------------------------------------ Text und Zeit

private val MD_LINK = Regex("""\[([^\]\n]{1,200})]\((https?://[^\s)]+)\)""")
private val BARE_LINK = Regex("""https?://[^\s<>()"']+""")
/** Zeichen für fett und Überschriften – Adressen stehen mit im Muster, damit "__" darin bleibt (twitch.tv/foo__bar). */
private val MD_MARKS = Regex("""https?://[^\s<>()"'*]+|\*\*|(?<!\w)__|__(?!\w)|^#{1,6}\s+""", RegexOption.MULTILINE)

/**
 * Panel- und Bio-Text sind Markdown: Links als [Text](Adresse) und nackte Adressen werden antippbar,
 * Fett-/Überschrift-Zeichen fallen weg.
 */
internal fun linkified(text: String, linkColor: Color): AnnotatedString {
    val clean = MD_MARKS.replace(text) { m -> m.value.takeIf { it.startsWith("http") }.orEmpty() }
    data class Hit(val range: IntRange, val label: String, val url: String)
    val hits = (MD_LINK.findAll(clean).map { Hit(it.range, it.groupValues[1], it.groupValues[2]) } +
        BARE_LINK.findAll(clean).map { Hit(it.range, it.value, it.value.trimEnd('.', ',', '!', '?')) })
        .sortedBy { it.range.first }
        .toList()
    val styles = TextLinkStyles(SpanStyle(color = linkColor))
    return buildAnnotatedString {
        var i = 0
        for (h in hits) {
            if (h.range.first < i) continue // nackte Adresse in einem [Text](Adresse)
            append(clean.substring(i, h.range.first))
            withLink(LinkAnnotation.Url(h.url, styles)) { append(h.label) }
            i = h.range.last + 1
        }
        if (i < clean.length) append(clean.substring(i))
    }
}

private val WEEKDAY = DateTimeFormatter.ofPattern("EEE", Locale.GERMANY)
private val DAY = DateTimeFormatter.ofPattern("EEE, d. MMM", Locale.GERMANY)
private val TIME = DateTimeFormatter.ofPattern("HH:mm", Locale.GERMANY)

private fun zoned(ms: Long) = Instant.ofEpochMilli(ms).atZone(ZoneId.systemDefault())

private fun time(ms: Long): String = TIME.format(zoned(ms))

/** "Heute", "Morgen" oder "Di., 9. Dez." */
private fun dayLabel(ms: Long): String {
    val d = zoned(ms).toLocalDate()
    val today = LocalDate.now()
    return when (d) {
        today -> "Heute"
        today.plusDays(1) -> "Morgen"
        else -> DAY.format(zoned(ms))
    }
}
