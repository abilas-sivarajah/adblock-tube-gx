package de.abilas.gxtube.ui.screens

import androidx.compose.runtime.setValue
import androidx.compose.runtime.getValue
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.GridItemSpan
import androidx.compose.foundation.lazy.grid.LazyGridItemSpanScope
import androidx.compose.foundation.lazy.grid.LazyGridState
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.pager.HorizontalPager
import androidx.compose.foundation.pager.rememberPagerState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Search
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
import androidx.compose.runtime.Stable
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.input.nestedscroll.NestedScrollConnection
import androidx.compose.ui.input.nestedscroll.NestedScrollSource
import androidx.compose.ui.input.nestedscroll.nestedScroll
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.layout.layout
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.ViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewModelScope
import androidx.lifecycle.viewmodel.compose.viewModel
import coil3.compose.AsyncImage
import de.abilas.gxtube.data.ChannelMeta
import de.abilas.gxtube.data.ChannelPage
import de.abilas.gxtube.data.ChannelSort
import de.abilas.gxtube.data.ChannelTab
import de.abilas.gxtube.data.Library
import de.abilas.gxtube.data.ListEntry
import de.abilas.gxtube.data.YouTubeRepo
import de.abilas.gxtube.ui.LocalNav
import de.abilas.gxtube.ui.components.VideoRowPlaceholder
import de.abilas.gxtube.ui.components.ShortCardPlaceholder
import de.abilas.gxtube.ui.components.Avatar
import de.abilas.gxtube.ui.components.BackTopBar
import de.abilas.gxtube.ui.components.Chip
import de.abilas.gxtube.ui.components.ErrorBox
import de.abilas.gxtube.ui.components.LoadMoreEffect
import de.abilas.gxtube.ui.components.LoadingBox
import de.abilas.gxtube.ui.components.PagedList
import de.abilas.gxtube.ui.components.PlaylistRow
import de.abilas.gxtube.ui.components.ShortCard
import de.abilas.gxtube.ui.components.SubscribeButton
import de.abilas.gxtube.ui.components.VerifiedIcon
import de.abilas.gxtube.ui.components.VideoRow
import de.abilas.gxtube.ui.shareText
import de.abilas.gxtube.ui.theme.Yt
import de.abilas.gxtube.util.Fmt
import kotlinx.coroutines.launch
import kotlin.math.roundToInt

class ChannelViewModel(private val url: String) : ViewModel() {
    var page by mutableStateOf<ChannelPage?>(null)
        private set
    var error by mutableStateOf<String?>(null)
        private set
    var selected by mutableIntStateOf(0)

    /** @Name, Abonnenten und Videozahl so, wie YouTube sie in der Kopfzeile schreibt. */
    var meta by mutableStateOf(ChannelMeta())
        private set

    /** Angebotene Sortierungen je Tab ("Neueste", "Beliebt", "Älteste"). */
    val sorts = mutableStateMapOf<String, List<ChannelSort>>()

    /** Gewählte Sortierung je Tab; fehlt der Eintrag, gilt YouTubes Standard. */
    private val sortChoice = mutableStateMapOf<String, Int>()
    private val lists = mutableMapOf<String, PagedList<ListEntry>>()
    private val extrasRequested = mutableSetOf<String>()

    init {
        load()
    }

    fun load() {
        error = null
        viewModelScope.launch {
            runCatching { YouTubeRepo.channel(url) }
                .onSuccess { p ->
                    page = p
                    // Kanalbild im Abo nachtragen
                    if (p.ref.avatar != null && Library.isSubscribed(Library.data.value, p.ref.url)) {
                        Library.setSubscriptionAvatar(p.ref.url, p.ref.avatar)
                    }
                    // Kopfzeile kommt mit den Sortierungen des Videos-Tabs (eine Anfrage für beides)
                    loadExtras(p.tabs.firstOrNull { YouTubeRepo.sortable(it.key) }?.key)
                }
                .onFailure { error = YouTubeRepo.errorText(it) }
        }
    }

    /** Kopfzeile und Sortierungen eines Tabs nachladen (einmal je Tab; ohne Tab nur die Kopfzeile). */
    fun loadExtras(tabKey: String?) {
        val p = page ?: return
        if (tabKey != null && !YouTubeRepo.sortable(tabKey) && meta != ChannelMeta()) return
        if (!extrasRequested.add(tabKey ?: "")) return
        viewModelScope.launch {
            runCatching { YouTubeRepo.channelExtras(p.ref.url, tabKey) }
                .onSuccess { (m, s) ->
                    if (m != ChannelMeta()) meta = m
                    if (tabKey != null && s.size > 1) sorts[tabKey] = s
                }
        }
    }

    /** Index der angezeigten Sortierung eines Tabs. */
    fun sortIndex(tab: ChannelTab): Int =
        sortChoice[tab.key] ?: sorts[tab.key]?.indexOfFirst { it.selected }?.coerceAtLeast(0) ?: 0

    fun chooseSort(tab: ChannelTab, index: Int) {
        val s = sorts[tab.key]?.getOrNull(index) ?: return
        if (s.selected) sortChoice.remove(tab.key) else sortChoice[tab.key] = index
    }

    private fun chosenSort(tab: ChannelTab): ChannelSort? =
        sortChoice[tab.key]?.let { sorts[tab.key]?.getOrNull(it) }

    /** Schlüssel der Liste, die gerade zu sehen ist (je Tab und Sortierung eine). */
    fun listKey(tab: ChannelTab): String = tab.key + "|" + chosenSort(tab)?.label.orEmpty()

    fun listFor(tab: ChannelTab): PagedList<ListEntry> {
        val sort = chosenSort(tab)
        return lists.getOrPut(listKey(tab)) {
            PagedList<ListEntry>(viewModelScope) { it.key }.also { l ->
                l.start {
                    val ref = page?.ref
                    if (sort == null || ref == null) YouTubeRepo.channelTab(tab) else YouTubeRepo.channelTabSorted(tab, ref, sort.token)
                }
            }
        }
    }
}

/** Kopfbereich, der beim Hochscrollen der Liste darunter verschwindet und beim Herunterziehen wiederkommt. */
@Stable
private class CollapsingHeader {
    var height by mutableIntStateOf(0)
    var offset by mutableFloatStateOf(0f)

    private fun shift(dy: Float): Offset {
        val new = (offset + dy).coerceIn(-height.toFloat(), 0f)
        val used = new - offset
        offset = new
        return Offset(0f, used)
    }

    val connection = object : NestedScrollConnection {
        // Nach oben: erst den Kopf einklappen, dann die Liste scrollen
        override fun onPreScroll(available: Offset, source: NestedScrollSource): Offset =
            if (available.y < 0f) shift(available.y) else Offset.Zero

        // Nach unten: erst die Liste bis oben, dann den Kopf wieder ausklappen
        override fun onPostScroll(consumed: Offset, available: Offset, source: NestedScrollSource): Offset =
            if (available.y > 0f) shift(available.y) else Offset.Zero
    }

    val modifier: Modifier = Modifier
        .clipToBounds()
        .layout { measurable, constraints ->
            val p = measurable.measure(constraints.copy(minHeight = 0, maxHeight = Constraints.Infinity))
            height = p.height
            if (offset < -p.height) offset = -p.height.toFloat()
            val y = offset.roundToInt()
            layout(p.width, (p.height + y).coerceAtLeast(0)) { p.place(0, y) }
        }
}

@Composable
fun ChannelScreen(url: String) {
    val vm: ChannelViewModel = viewModel(key = "channel-$url") { ChannelViewModel(url) }
    val nav = LocalNav.current
    val context = LocalContext.current
    val lib by Library.data.collectAsStateWithLifecycle()
    val page = vm.page

    Column(Modifier.fillMaxSize()) {
        BackTopBar(page?.ref?.name ?: "") {
            IconButton(onClick = { nav.openSearch(page?.ref?.name.orEmpty(), youtube = true) }) {
                Icon(Icons.Outlined.Search, "Suchen", tint = Yt.colors.text)
            }
            IconButton(onClick = { shareText(context, page?.ref?.url ?: url) }) {
                Icon(Icons.Outlined.Share, "Teilen", tint = Yt.colors.text)
            }
        }
        when {
            page == null && vm.error != null -> {
                ErrorBox(vm.error.orEmpty(), onRetry = { vm.load() })
                return@Column
            }
            page == null -> {
                LoadingBox()
                return@Column
            }
        }
        val p = page!!
        val tabs = p.tabs.filter { lib.settings.shortsEnabled || it.key != "shorts" }
        val pager = rememberPagerState(initialPage = vm.selected.coerceIn(0, (tabs.size - 1).coerceAtLeast(0))) { tabs.size }
        val scope = rememberCoroutineScope()
        val header = remember { CollapsingHeader() }

        LaunchedEffect(pager, tabs) {
            snapshotFlow { pager.currentPage }.collect { i ->
                vm.selected = i
                tabs.getOrNull(i)?.let { vm.loadExtras(it.key) }
            }
        }

        Column(
            Modifier
                .fillMaxSize()
                .nestedScroll(header.connection),
        ) {
            Column(header.modifier) {
                ChannelHeader(p, vm.meta, Library.isSubscribed(lib, p.ref.url))
            }
            if (tabs.isEmpty()) {
                ErrorBox("Dieser Kanal hat keine Inhalte.", onRetry = null)
                return@Column
            }
            PrimaryScrollableTabRow(
                selectedTabIndex = pager.currentPage,
                containerColor = Yt.colors.background,
                contentColor = Yt.colors.text,
                edgePadding = 8.dp,
                indicator = {
                    TabRowDefaults.PrimaryIndicator(
                        Modifier.tabIndicatorOffset(pager.currentPage, matchContentSize = true),
                        width = Dp.Unspecified,
                        color = Yt.colors.text,
                    )
                },
                divider = { HorizontalDivider(color = Yt.colors.divider) },
            ) {
                tabs.forEachIndexed { i, t ->
                    Tab(
                        selected = i == pager.currentPage,
                        onClick = { scope.launch { pager.animateScrollToPage(i) } },
                        selectedContentColor = Yt.colors.text,
                        unselectedContentColor = Yt.colors.textSecondary,
                        text = { Text(t.label, fontSize = 15.sp, fontWeight = FontWeight.Medium) },
                    )
                }
            }
            HorizontalPager(
                state = pager,
                key = { tabs[it].key },
                modifier = Modifier
                    .weight(1f)
                    .fillMaxWidth(),
            ) { i ->
                ChannelTabPage(vm, tabs[i], lib.settings.shortsEnabled)
            }
        }
    }
}

@Composable
private fun ChannelHeader(p: ChannelPage, meta: ChannelMeta, subscribed: Boolean) {
    val ref = p.ref
    var descriptionOpen by rememberSaveable { mutableStateOf(false) }
    if (p.banner != null) {
        AsyncImage(
            model = p.banner,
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
            Avatar(ref.avatar, ref.name, 72.dp)
            Spacer(Modifier.width(16.dp))
            Column(Modifier.weight(1f)) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text(
                        ref.name,
                        fontSize = 22.sp,
                        fontWeight = FontWeight.Bold,
                        color = Yt.colors.text,
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.weight(1f, fill = false),
                    )
                    if (ref.verified) VerifiedIcon()
                }
                meta.handle?.let {
                    Text(it, fontSize = 13.sp, fontWeight = FontWeight.Medium, color = Yt.colors.text, maxLines = 1)
                }
                Text(
                    Fmt.joinDot(meta.subscribers ?: Fmt.subscribers(ref.subscriberCount), meta.videos),
                    fontSize = 13.sp,
                    color = Yt.colors.textSecondary,
                    maxLines = 2,
                )
            }
        }
        if (!ref.description.isNullOrBlank()) {
            Spacer(Modifier.height(10.dp))
            Text(
                ref.description,
                fontSize = 13.sp,
                color = Yt.colors.textSecondary,
                maxLines = if (descriptionOpen) Int.MAX_VALUE else 2,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.clickable { descriptionOpen = !descriptionOpen },
            )
        }
        Spacer(Modifier.height(12.dp))
        SubscribeButton(subscribed, modifier = Modifier.fillMaxWidth()) {
            Library.toggleSubscription(ref.url, ref.name, ref.avatar)
        }
    }
}

@Composable
private fun ChannelTabPage(vm: ChannelViewModel, tab: ChannelTab, shortsEnabled: Boolean) {
    val nav = LocalNav.current
    val list = vm.listFor(tab)
    val sorts = vm.sorts[tab.key].orEmpty()
    val shortsTab = tab.key == "shorts"
    // Je Sortierung eine eigene Scroll-Position (bleibt beim Wechseln der Tabs und Zurückkehren erhalten)
    val grid = rememberSaveable(vm.listKey(tab), saver = LazyGridState.Saver) { LazyGridState() }
    val full: LazyGridItemSpanScope.() -> GridItemSpan = { GridItemSpan(maxLineSpan) }

    LoadMoreEffect(grid, enabled = list.hasMore) { list.loadMore() }

    LazyVerticalGrid(
        columns = if (shortsTab) GridCells.Adaptive(110.dp) else GridCells.Adaptive(360.dp),
        state = grid,
        contentPadding = if (shortsTab) PaddingValues(start = 12.dp, end = 12.dp, bottom = 80.dp) else PaddingValues(bottom = 80.dp),
        horizontalArrangement = Arrangement.spacedBy(if (shortsTab) 6.dp else 0.dp),
        verticalArrangement = Arrangement.spacedBy(if (shortsTab) 6.dp else 0.dp),
        modifier = Modifier.fillMaxSize(),
    ) {
        if (sorts.isNotEmpty()) {
            item(span = full, key = "sorts") {
                Row(
                    Modifier
                        .fillMaxWidth()
                        .horizontalScroll(rememberScrollState())
                        .padding(horizontal = if (shortsTab) 0.dp else 12.dp, vertical = 10.dp),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    val current = vm.sortIndex(tab)
                    sorts.forEachIndexed { i, s -> Chip(s.label, i == current, onClick = { vm.chooseSort(tab, i) }) }
                }
            }
        } else {
            item(span = full, key = "top") { Spacer(Modifier.height(6.dp)) }
        }
        val entries = list.items.filter { shortsEnabled || !(it is ListEntry.Video && it.video.looksLikeShort) }
        items(
            entries,
            key = { "e-" + it.key },
            span = { e -> if (shortsTab && e is ListEntry.Video) GridItemSpan(1) else GridItemSpan(maxLineSpan) },
        ) { e ->
            when (e) {
                is ListEntry.Video -> if (shortsTab) {
                    ShortCard(e.video.copy(isShort = true), onClick = { nav.openVideo(e.video.copy(isShort = true)) })
                } else {
                    VideoRow(e.video, onClick = { nav.openVideo(e.video) }, showChannel = false)
                }
                is ListEntry.Playlist -> PlaylistRow(e.playlist, onClick = { nav.openPlaylist(e.playlist.url) })
                is ListEntry.Channel -> Unit
            }
        }
        if (list.loading && entries.isEmpty()) {
            // Erstes Laden: graue Platzhalter in der Form der Liste
            if (shortsTab) {
                items(9, key = { "ph-$it" }) { ShortCardPlaceholder() }
            } else {
                items(6, key = { "ph-$it" }, span = { GridItemSpan(maxLineSpan) }) { VideoRowPlaceholder() }
            }
        } else if (list.loading) {
            item(span = full, key = "loading") { LoadingBox() }
        }
        if (!list.loading && entries.isEmpty()) {
            item(span = full, key = "empty") {
                ErrorBox(list.error ?: "Hier gibt es nichts.", onRetry = if (list.error != null) ({ list.reload(false) }) else null)
            }
        }
    }
}
