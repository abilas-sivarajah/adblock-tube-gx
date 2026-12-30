package de.abilas.gxtube.ui.screens

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.outlined.Search
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.TextStyle
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Delete
import androidx.compose.material.icons.outlined.History
import androidx.compose.material.icons.outlined.Schedule
import androidx.compose.material.icons.outlined.ThumbUp
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import androidx.lifecycle.viewmodel.compose.viewModel
import de.abilas.gxtube.data.Account
import de.abilas.gxtube.data.VideoItem
import de.abilas.gxtube.ui.components.Chip
import de.abilas.gxtube.ui.components.ErrorBox
import de.abilas.gxtube.ui.components.LoadMoreEffect
import de.abilas.gxtube.ui.components.LoadingBox
import de.abilas.gxtube.ui.components.PagedList
import de.abilas.gxtube.data.Library
import de.abilas.gxtube.data.OriginalTitles
import de.abilas.gxtube.data.filterShorts
import de.abilas.gxtube.ui.LocalNav
import de.abilas.gxtube.ui.components.Avatar
import de.abilas.gxtube.ui.components.BackTopBar
import de.abilas.gxtube.ui.components.EmptyBox
import de.abilas.gxtube.ui.components.MenuAction
import de.abilas.gxtube.ui.components.PrimaryPill
import de.abilas.gxtube.ui.components.SubscribeButton
import de.abilas.gxtube.ui.components.VideoRow
import de.abilas.gxtube.ui.theme.Yt
import de.abilas.gxtube.player.PlayerController

class AccountListViewModel(kind: String) : ViewModel() {
    val list = PagedList<VideoItem>(viewModelScope) { it.id }

    init {
        list.start {
            when (kind) {
                "later" -> Account.playlist("WL")
                "liked" -> Account.playlist("LL")
                else -> Account.history()
            }
        }
    }
}

/** Verlauf, "Später ansehen" und "Mag ich". */
@Composable
fun LibraryScreen(kind: String) {
    val nav = LocalNav.current
    val lib by Library.data.collectAsStateWithLifecycle()
    val account by Account.state.collectAsStateWithLifecycle()
    var confirmClear by remember { mutableStateOf(false) }
    var fromAccount by rememberSaveable { mutableStateOf(true) }

    if (account != null && fromAccount) {
        AccountList(kind, onLocal = { fromAccount = false })
        return
    }

    val title = when (kind) {
        "later" -> "Später ansehen"
        "liked" -> "Videos mit \"Mag ich\""
        else -> "Verlauf"
    }
    var query by rememberSaveable { mutableStateOf("") }
    val titles by OriginalTitles.titles.collectAsStateWithLifecycle()
    val videos = when (kind) {
        "later" -> lib.watchLater
        "liked" -> lib.liked
        else -> lib.history.map { it.video }
    }.filterShorts(lib.settings.shortsEnabled).map { it.asStored() }
    val shown = videos.matching(query, titles)

    Column(Modifier.fillMaxSize()) {
        BackTopBar(title) {
            if (kind == "history" && videos.isNotEmpty()) {
                TextButton(onClick = { confirmClear = true }) { Text("Löschen", color = Yt.colors.text) }
            }
            if (kind == "later") {
                val seen = remember(lib.history) { lib.history.filter { it.finished }.map { it.video.id }.toSet() }
                if (videos.any { it.id in seen }) {
                    TextButton(onClick = { Library.removeWatchedFromLater() }) { Text("Gesehene entfernen", color = Yt.colors.text) }
                }
            }
        }
        if (account != null) SourceChips(fromAccount = false) { fromAccount = it }
        if (videos.isEmpty()) {
            EmptyBox(
                when (kind) {
                    "later" -> Icons.Outlined.Schedule
                    "liked" -> Icons.Outlined.ThumbUp
                    else -> Icons.Outlined.History
                },
                "Noch leer",
                when (kind) {
                    "later" -> "Tippe bei einem Video auf \"Speichern\", um es hier abzulegen."
                    "liked" -> "Videos, die du mit \"Mag ich\" markierst, landen hier."
                    else -> if (lib.settings.historyEnabled) "Videos, die du ansiehst, erscheinen hier."
                    else "Der Verlauf ist in den Einstellungen pausiert."
                },
            )
            return@Column
        }
        LazyColumn(contentPadding = PaddingValues(bottom = 80.dp)) {
            // Erst ab ein paar Einträgen lohnt das Suchfeld
            if (videos.size > 5 || query.isNotEmpty()) {
                item(key = "suche") {
                    ListSearchField(query, if (kind == "history") "Im Verlauf suchen" else "In der Liste suchen") { query = it }
                }
            }
            if (shown.isEmpty()) {
                item(key = "nichts") { ErrorBox("Nichts zu „${query.trim()}“ gefunden.", null) }
            }
            if (kind != "history" && query.isBlank()) {
                item {
                    Row(Modifier.padding(16.dp), verticalAlignment = Alignment.CenterVertically) {
                        Text("${videos.size} Videos", color = Yt.colors.textSecondary, modifier = Modifier.weight(1f))
                        PrimaryPill("Alle abspielen", onClick = { PlayerController.play(videos.first(), videos) })
                    }
                }
            }
            itemsIndexed(shown, key = { _, v -> v.id }) { index, v ->
                val remove = MenuAction(
                    when (kind) {
                        "later" -> "Aus \"Später ansehen\" entfernen"
                        "liked" -> "Aus \"Mag ich\" entfernen"
                        else -> "Aus dem Verlauf entfernen"
                    },
                    Icons.Outlined.Delete,
                ) {
                    when (kind) {
                        "later" -> Library.toggleWatchLater(v)
                        "liked" -> Library.toggleLike(v)
                        else -> Library.removeFromHistory(v.id)
                    }
                }
                VideoRow(
                    v,
                    onClick = { if (kind == "history") nav.openVideo(v) else PlayerController.play(v, videos) },
                    extraMenu = listOf(remove),
                    index = if (kind == "history" || query.isNotBlank()) null else index + 1,
                )
            }
        }
    }

    if (confirmClear) {
        AlertDialog(
            onDismissRequest = { confirmClear = false },
            title = { Text("Verlauf löschen?") },
            text = { Text("Alle angesehenen Videos und Wiedergabepositionen werden entfernt.") },
            confirmButton = {
                TextButton(onClick = {
                    Library.clearHistory()
                    confirmClear = false
                }) { Text("Löschen") }
            },
            dismissButton = { TextButton(onClick = { confirmClear = false }) { Text("Abbrechen") } },
        )
    }
}

/** Videos, in deren Titel (gemerkt oder Original aus [titles], das auch angezeigt wird) oder Kanalnamen alle Wörter von [query] vorkommen. */
internal fun List<VideoItem>.matching(query: String, titles: Map<String, String?> = emptyMap()): List<VideoItem> {
    val words = query.trim().lowercase().split(Regex("\\s+")).filter { it.isNotEmpty() }
    if (words.isEmpty()) return this
    return filter { v -> "${v.title} ${titles[v.id].orEmpty()} ${v.channelName}".lowercase().let { text -> words.all { it in text } } }
}

@Composable
private fun ListSearchField(value: String, hint: String, onChange: (String) -> Unit) {
    Row(
        Modifier
            .padding(horizontal = 12.dp, vertical = 8.dp)
            .fillMaxWidth()
            .clip(RoundedCornerShape(20.dp))
            .background(Yt.colors.chip)
            .padding(start = 14.dp, end = 4.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Icon(Icons.Outlined.Search, null, tint = Yt.colors.textSecondary, modifier = Modifier.size(20.dp))
        Spacer(Modifier.width(10.dp))
        Box(Modifier.weight(1f).heightIn(min = 40.dp), contentAlignment = Alignment.CenterStart) {
            if (value.isEmpty()) Text(hint, color = Yt.colors.textSecondary, fontSize = 15.sp)
            BasicTextField(
                value,
                onChange,
                singleLine = true,
                textStyle = TextStyle(color = Yt.colors.text, fontSize = 15.sp),
                cursorBrush = SolidColor(Yt.colors.text),
                // Der graue Hinweis verschwindet beim Tippen – TalkBack braucht den Namen des Feldes trotzdem
                modifier = Modifier.fillMaxWidth().semantics { contentDescription = hint },
            )
        }
        if (value.isNotEmpty()) {
            IconButton(onClick = { onChange("") }, modifier = Modifier.size(40.dp)) {
                Icon(Icons.Filled.Close, "Leeren", tint = Yt.colors.textSecondary, modifier = Modifier.size(18.dp))
            }
        }
    }
}

/** Alle Abos, alphabetisch, mit Abo-Knopf. */
@Composable
fun ManageSubscriptionsScreen() {
    val nav = LocalNav.current
    val lib by Library.data.collectAsStateWithLifecycle()
    val subs = lib.subscriptions.sortedBy { it.name.lowercase() }
    Column(Modifier.fillMaxSize()) {
        BackTopBar("Abos (${subs.size})")
        LazyColumn(contentPadding = PaddingValues(bottom = 80.dp)) {
            items(subs, key = { it.url }) { s ->
                Row(
                    Modifier
                        .fillMaxWidth()
                        .clickable { nav.openChannel(s.url) }
                        .padding(horizontal = 16.dp, vertical = 10.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Avatar(s.avatar, s.name, 40.dp)
                    Spacer(Modifier.width(16.dp))
                    Text(s.name, fontSize = 15.sp, color = Yt.colors.text, modifier = Modifier.weight(1f), maxLines = 1)
                    SubscribeButton(subscribed = true, small = true) { Library.toggleSubscription(s.url, s.name, s.avatar) }
                }
            }
        }
    }
}

@Composable
private fun SourceChips(fromAccount: Boolean, onChange: (Boolean) -> Unit) {
    Row(
        Modifier.padding(horizontal = 12.dp, vertical = 6.dp),
        horizontalArrangement = androidx.compose.foundation.layout.Arrangement.spacedBy(8.dp),
    ) {
        Chip("YouTube-Konto", fromAccount, { onChange(true) })
        Chip("Auf diesem Handy", !fromAccount, { onChange(false) })
    }
}

/** Liste direkt aus dem YouTube-Konto. */
@Composable
private fun AccountList(kind: String, onLocal: () -> Unit) {
    val nav = LocalNav.current
    val vm: AccountListViewModel = viewModel(key = "account-$kind") { AccountListViewModel(kind) }
    val listState = rememberLazyListState()
    val lib by Library.data.collectAsStateWithLifecycle()
    val videos = vm.list.items.filterShorts(lib.settings.shortsEnabled)
    LoadMoreEffect(listState, enabled = vm.list.hasMore) { vm.list.loadMore() }
    // Geladen sind erst die Seiten, die man gesehen hat – der Rest kommt im Hintergrund in die Warteschlange
    fun playFrom(v: VideoItem) = PlayerController.playList(v, videos, vm.list.nextPage) { it.filterShorts(lib.settings.shortsEnabled) }
    Column(Modifier.fillMaxSize()) {
        BackTopBar(
            when (kind) {
                "later" -> "Später ansehen"
                "liked" -> "Videos mit \"Mag ich\""
                else -> "Verlauf"
            },
        )
        SourceChips(fromAccount = true) { if (!it) onLocal() }
        LazyColumn(state = listState, contentPadding = PaddingValues(bottom = 80.dp)) {
            if (kind != "history" && videos.isNotEmpty()) {
                item {
                    Row(Modifier.padding(16.dp), verticalAlignment = Alignment.CenterVertically) {
                        Text("${videos.size}${if (vm.list.hasMore) "+" else ""} Videos", color = Yt.colors.textSecondary, modifier = Modifier.weight(1f))
                        PrimaryPill("Alle abspielen", onClick = { playFrom(videos.first()) })
                    }
                }
            }
            itemsIndexed(videos, key = { _, v -> v.id }) { index, v ->
                VideoRow(
                    v,
                    onClick = { if (kind == "history") nav.openVideo(v) else playFrom(v) },
                    index = if (kind == "history") null else index + 1,
                )
            }
            if (vm.list.loading) item { LoadingBox() }
            if (!vm.list.loading && vm.list.error != null && videos.isEmpty()) {
                item { ErrorBox(vm.list.error.orEmpty(), onRetry = { vm.list.reload(false) }) }
            }
            if (!vm.list.loading && vm.list.error == null && videos.isEmpty()) {
                item { ErrorBox("Diese Liste ist in deinem Konto leer.", null) }
            }
        }
    }
}
