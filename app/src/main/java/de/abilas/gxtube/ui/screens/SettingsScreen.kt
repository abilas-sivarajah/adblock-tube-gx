package de.abilas.gxtube.ui.screens

import android.content.ClipData
import android.content.ClipboardManager
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Checkbox
import androidx.compose.material3.CheckboxDefaults
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.RadioButton
import androidx.compose.material3.RadioButtonDefaults
import androidx.compose.material3.Switch
import androidx.compose.material3.SwitchDefaults
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import de.abilas.gxtube.player.PlayerController
import de.abilas.gxtube.twitch.TwitchAccount
import de.abilas.gxtube.twitch.TwitchAdLog
import de.abilas.gxtube.ui.LocalNav
import de.abilas.gxtube.ui.twitch.twitchAdNote
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import de.abilas.gxtube.update.Updater
import kotlinx.coroutines.launch
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import de.abilas.gxtube.BuildConfig
import de.abilas.gxtube.GxTubeApp
import de.abilas.gxtube.data.DeArrow
import de.abilas.gxtube.data.Library
import de.abilas.gxtube.data.Quality
import de.abilas.gxtube.data.SponsorBlock
import de.abilas.gxtube.ui.components.BackTopBar
import de.abilas.gxtube.ui.theme.Yt
import de.abilas.gxtube.ui.theme.YtColors

private val countries = linkedMapOf(
    "DE" to "Deutschland", "AT" to "Österreich", "CH" to "Schweiz", "US" to "USA",
    "GB" to "Großbritannien", "FR" to "Frankreich", "IT" to "Italien", "ES" to "Spanien",
    "NL" to "Niederlande", "PL" to "Polen", "TR" to "Türkei", "IN" to "Indien", "LK" to "Sri Lanka",
)
private val languages = linkedMapOf("de" to "Deutsch", "en" to "English", "ta" to "தமிழ் (Tamil)", "tr" to "Türkçe")
private val themes = linkedMapOf("system" to "Wie das System", "dark" to "Dunkel", "black" to "Schwarz (OLED)", "light" to "Hell")
private val twitchLanguages = linkedMapOf("de" to "Auf Deutsch", "en" to "Auf Englisch", "" to "Alle Sprachen")

private val proxyModes = linkedMapOf("fallback" to "Als Notlösung", "always" to "Immer", "off" to "Aus")

private val captionLanguages = linkedMapOf("de" to "Deutsch", "en" to "Englisch", "" to "Erste verfügbare")

@Composable
fun SettingsScreen() {
    val context = LocalContext.current
    val lib by Library.data.collectAsStateWithLifecycle()
    val s = lib.settings
    var dialog by remember { mutableStateOf<String?>(null) }
    val scope = rememberCoroutineScope()

    Column(Modifier.fillMaxSize()) {
        BackTopBar("Einstellungen")
        LazyColumn(contentPadding = PaddingValues(bottom = 80.dp)) {
            item { Header("Wiedergabe") }
            item { ChoiceRow("Videoqualität im WLAN", Quality.label(s.qualityWifi)) { dialog = "wifi" } }
            item { ChoiceRow("Videoqualität mit mobilen Daten", Quality.label(s.qualityMobile)) { dialog = "mobile" } }
            item {
                SwitchRow("Hintergrundwiedergabe", "Ton läuft weiter, wenn du die App verlässt oder den Bildschirm sperrst", s.backgroundPlay) {
                    Library.updateSettings { st -> st.copy(backgroundPlay = it) }
                }
            }
            item {
                SwitchRow("Bild-im-Bild", "Video läuft in einem kleinen Fenster weiter, wenn du zum Startbildschirm wechselst", s.pipOnLeave) {
                    Library.updateSettings { st -> st.copy(pipOnLeave = it) }
                }
            }
            item {
                SwitchRow("Autoplay", "Nach dem Video automatisch ein ähnliches abspielen", s.autoplay) {
                    Library.updateSettings { st -> st.copy(autoplay = it) }
                }
            }
            item {
                SwitchRow("Untertitel automatisch", "Untertitel gleich einschalten, wenn es welche in deiner Sprache gibt – sonst über „CC“ im Player", s.captions) {
                    Library.updateSettings { st -> st.copy(captions = it) }
                }
            }
            if (s.captions) {
                item { ChoiceRow("Sprache der Untertitel", captionLanguages[s.captionLang] ?: s.captionLang) { dialog = "captions" } }
            }

            item { Header("Werbung") }
            item {
                Text(
                    "Videowerbung gibt es in GX Tube nicht: Die Videos werden direkt geladen, ohne die Werbedaten von YouTube.",
                    fontSize = 13.sp,
                    color = Yt.colors.textSecondary,
                    modifier = Modifier.padding(horizontal = 16.dp, vertical = 4.dp),
                )
            }
            item {
                SwitchRow(
                    "Gesponserte Abschnitte überspringen",
                    "SponsorBlock: von der Community markierte Werbung im Video selbst (\"Dieses Video wird gesponsert von …\")",
                    s.sponsorBlock,
                ) { Library.updateSettings { st -> st.copy(sponsorBlock = it) } }
            }
            if (s.sponsorBlock) {
                item { ChoiceRow("Was übersprungen wird", s.sponsorCategories.joinToString(", ") { SponsorBlock.label(it) }.ifEmpty { "Nichts ausgewählt" }) { dialog = "sponsor" } }
                item {
                    Text(
                        "Dazu: Highlight des Videos (Knopf unter dem Video), als „stumm“ markierte Abschnitte werden stumm geschaltet, Kapitel aus SponsorBlock, wenn YouTube keine hat. Nach dem Überspringen holt „Rückgängig“ den Abschnitt zurück.",
                        fontSize = 13.sp,
                        color = Yt.colors.textSecondary,
                        modifier = Modifier.padding(horizontal = 16.dp, vertical = 4.dp),
                    )
                }
            }

            item { Header("Community") }
            item {
                SwitchRow(
                    "DeArrow",
                    "Titel und Vorschaubilder ohne Clickbait (DeArrow-Community). Titel kommen anonym über einen Teil des Hashs der Video-ID; eigene Vorschaubilder lädt der DeArrow-Server",
                    s.dearrow,
                ) {
                    if (!it) DeArrow.clear()
                    Library.updateSettings { st -> st.copy(dearrow = it) }
                }
            }
            item {
                SwitchRow(
                    "Dislikes anzeigen",
                    "Daumen nach unten unter dem Video (Schätzung von Return YouTube Dislike – die Video-ID geht dafür an returnyoutubedislikeapi.com)",
                    s.returnDislike,
                ) { Library.updateSettings { st -> st.copy(returnDislike = it) } }
            }

            item { Header("Twitch") }
            item {
                val account by TwitchAccount.state.collectAsStateWithLifecycle()
                val nav = LocalNav.current
                val a = account
                when {
                    a == null -> ChoiceRow("Bei Twitch anmelden", "Zum Chatten, für gefolgte Kanäle und Abo-Streams (wie Twitch auf dem Fernseher)") { nav.openTwitchLogin() }
                    a.expired -> ChoiceRow("Twitch-Anmeldung abgelaufen", "Tippen, um dich neu anzumelden") { nav.openTwitchLogin() }
                    else -> ChoiceRow("Angemeldet als ${a.user.name}", "Tippen zum Abmelden") { dialog = "twitch-logout" }
                }
            }
            item {
                SwitchRow("Chat bei Live-Streams", "Den Stream-Chat unter dem Video zeigen", s.twitchChat) {
                    Library.updateSettings { st -> st.copy(twitchChat = it) }
                }
            }
            item {
                SwitchRow("Chat im Querformat", "Den Chat im Vollbild rechts neben dem Video zeigen (auch über den Chat-Knopf im Player)", s.twitchLandscapeChat) {
                    Library.updateSettings { st -> st.copy(twitchLandscapeChat = it) }
                }
                SwitchRow("Chat über dem Video", "Im Querformat halbtransparent über das Bild legen, statt das Video schmaler zu machen", s.twitchChatOverlay) {
                    Library.updateSettings { st -> st.copy(twitchChatOverlay = it) }
                }
            }
            item {
                SwitchRow("Letzte Chat-Nachrichten laden", "Beim Öffnen die Nachrichten der letzten Minuten zeigen (über recent-messages.robotty.de)", s.twitchChatHistory) {
                    Library.updateSettings { st -> st.copy(twitchChatHistory = it) }
                }
            }
            item {
                SwitchRow("Uhrzeit im Chat", "Vor jeder Chat-Nachricht die Uhrzeit zeigen", s.twitchChatTimestamps) {
                    Library.updateSettings { st -> st.copy(twitchChatTimestamps = it) }
                }
            }
            item {
                SwitchRow(
                    "Werbung als gesehen melden",
                    "Ad-Spoofing: meldet Twitch-Werbung sofort als angesehen, damit der Stream ohne Wechsel weiterläuft. Nutzt dein Konto, wenn du angemeldet bist – aus, wenn du das nicht willst; dann übernehmen allein die Ersatz-Sitzungen",
                    s.twitchAdSpoofing,
                ) { Library.updateSettings { st -> st.copy(twitchAdSpoofing = it) } }
            }
            item {
                SwitchRow(
                    "Aufzeichnung statt schwarzem Bild",
                    "Zeigt Twitch überall Werbung, läuft der Stream so lange ein paar Sekunden zeitversetzt aus seiner laufenden Aufzeichnung weiter – wenn der Kanal eine hat",
                    s.twitchArchive,
                ) { Library.updateSettings { st -> st.copy(twitchArchive = it) } }
            }
            item { ChoiceRow("Werbefreier Proxy", proxyModes[s.twitchProxyMode] ?: s.twitchProxyMode) { dialog = "twitch-proxy" } }
            if (s.twitchProxyMode != "off") {
                item { ChoiceRow("Proxy-Adressen", s.twitchProxyUrl.ifBlank { "luminous.dev" }) { dialog = "twitch-proxy-url" } }
            }
            item {
                Text(
                    "Der Proxy holt die Stream-Playlist über einen Server in einem Land ohne Twitch-Werbung. Über ihn laufen nur die Playlists – das Video, dein Konto und deine Geräte-ID nie. Er sieht aber, welchen Kanal du schaust. „Als Notlösung“ fragt ihn nur, wenn keine eigene Sitzung werbefrei ist. Eigener HTTP-Proxy (z. B. TTV LOL PRO v2): httpproxy://host:port.",
                    fontSize = 13.sp,
                    color = Yt.colors.textSecondary,
                    modifier = Modifier.padding(horizontal = 16.dp, vertical = 4.dp),
                )
            }
            item {
                SwitchRow(
                    "Höhere Qualität (bis 1440p, HEVC/AV1)",
                    "Enhanced Broadcasting: Streams, die es anbieten, in besserer Qualität – wenn das Handy HEVC oder AV1 kann (sonst bleibt es bei H.264). Werbung wird dann verdeckt statt durch ein schwarzes Bild ersetzt. Gilt ab dem nächsten Stream",
                    s.twitchEnhanced,
                ) { Library.updateSettings { st -> st.copy(twitchEnhanced = it) } }
            }
            item {
                var copied by remember { mutableStateOf<String?>(null) }
                ChoiceRow("Protokoll des Werbeblockers kopieren", copied ?: "Falls doch einmal Werbung durchkommt: Hier steht, was der Blocker gemacht hat (ohne Konto- und Proxy-Zugangsdaten)") {
                    val now = PlayerController.now.value?.video?.takeIf { it.isTwitch }
                    val text = TwitchAdLog.text(s, now?.let { it.twitchLogin ?: it.id }, TwitchAccount.loggedIn)
                    context.getSystemService(ClipboardManager::class.java)?.setPrimaryClip(ClipData.newPlainText("GX Tube Protokoll", text))
                    copied = if (TwitchAdLog.size > 0) "Kopiert (${TwitchAdLog.size} Einträge)" else "Kopiert – noch keine Werbepause seit dem Start"
                }
            }
            item { ChoiceRow("Beliebte Streams", twitchLanguages[s.twitchLanguage] ?: s.twitchLanguage) { dialog = "twitch-language" } }
            item {
                Text(
                    twitchAdNote(),
                    fontSize = 13.sp,
                    color = Yt.colors.textSecondary,
                    modifier = Modifier.padding(horizontal = 16.dp, vertical = 4.dp),
                )
            }

            item { Header("Inhalte") }
            item { ChoiceRow("Land (Trends, Inhalte)", countries[s.country] ?: s.country) { dialog = "country" } }
            item { ChoiceRow("Sprache (Datumsangaben, Titel)", languages[s.language] ?: s.language) { dialog = "language" } }
            item {
                SwitchRow(
                    "Shorts anzeigen",
                    if (s.shortsEnabled) "Aus = Shorts überall ausblenden: Tab, Startseite, Abos, Suche, Kanäle, ähnliche Videos"
                    else "Shorts sind komplett ausgeblendet",
                    s.shortsEnabled,
                ) { Library.updateSettings { st -> st.copy(shortsEnabled = it) } }
            }
            if (s.shortsEnabled) {
                item {
                    SwitchRow("Shorts-Leiste auf der Startseite", null, s.shortsOnHome) {
                        Library.updateSettings { st -> st.copy(shortsOnHome = it) }
                    }
                }
            }

            item { Header("Verlauf") }
            item {
                SwitchRow("Wiedergabeverlauf speichern", "Wird auch für \"Weiter ansehen\" und die Startseite genutzt", s.historyEnabled) {
                    Library.updateSettings { st -> st.copy(historyEnabled = it) }
                }
            }
            item {
                SwitchRow("Suchverlauf speichern", null, s.searchHistoryEnabled) {
                    Library.updateSettings { st -> st.copy(searchHistoryEnabled = it) }
                }
            }
            item { ChoiceRow("Wiedergabeverlauf löschen", "${lib.history.size} Einträge") { dialog = "clear-history" } }
            item { ChoiceRow("Suchverlauf löschen", "${lib.searchHistory.size} bei YouTube, ${lib.twitchSearchHistory.size} bei Twitch") { Library.clearSearchHistory() } }
            item {
                ChoiceRow("\"Kein Interesse\" zurücksetzen", "${lib.hidden.size} ausgeblendete Videos") {
                    Library.update { it.copy(hidden = emptySet()) }
                }
            }

            item { Header("Design") }
            item { ChoiceRow("Darstellung", themes[s.theme] ?: s.theme) { dialog = "theme" } }
            item {
                SwitchRow("Ambient-Modus", "Im dunklen Design leuchten die Farben des Videos weich unter dem Player", s.ambient) {
                    Library.updateSettings { st -> st.copy(ambient = it) }
                }
            }

            item { Header("Über") }
            item {
                SwitchRow("Automatisch nach Updates suchen", "Beim Öffnen der App auf GitHub nachsehen", s.autoUpdateCheck) {
                    Library.updateSettings { st -> st.copy(autoUpdateCheck = it) }
                }
            }
            item {
                val update by Updater.state.collectAsStateWithLifecycle()
                ChoiceRow(
                    "Nach Updates suchen",
                    when (update) {
                        is Updater.State.Checking -> "Wird geprüft …"
                        is Updater.State.UpToDate -> "Du hast die neueste Version (${Updater.currentVersion})"
                        else -> "Installiert: ${Updater.currentVersion}"
                    },
                ) { Updater.checkNow() }
            }
            item {
                Text(
                    "GX Tube ${BuildConfig.VERSION_NAME}\n" +
                        "Werbefreie YouTube-App. Videos, Suche und Kanäle kommen über NewPipe Extractor " +
                        "(GPLv3), gesponserte Abschnitte über SponsorBlock. Alle Daten (Abos, Verlauf) bleiben auf dem Handy.",
                    fontSize = 13.sp,
                    color = Yt.colors.textSecondary,
                    modifier = Modifier.padding(16.dp),
                )
            }
        }
    }

    when (dialog) {
        "wifi" -> RadioDialog("Videoqualität im WLAN", Quality.choices.associateWith { Quality.label(it) }, s.qualityWifi, { dialog = null }) { v ->
            Library.updateSettings { it.copy(qualityWifi = v) }
        }
        "mobile" -> RadioDialog("Videoqualität mit mobilen Daten", Quality.choices.associateWith { Quality.label(it) }, s.qualityMobile, { dialog = null }) { v ->
            Library.updateSettings { it.copy(qualityMobile = v) }
        }
        "country" -> RadioDialog("Land", countries, s.country, { dialog = null }) { v ->
            Library.updateSettings { it.copy(country = v) }
            GxTubeApp.applyRegion()
        }
        "language" -> RadioDialog("Sprache", languages, s.language, { dialog = null }) { v ->
            Library.updateSettings { it.copy(language = v) }
            GxTubeApp.applyRegion()
        }
        "theme" -> RadioDialog("Darstellung", themes, s.theme, { dialog = null }) { v ->
            Library.updateSettings { it.copy(theme = v) }
        }
        "sponsor" -> SponsorDialog(s.sponsorCategories) { dialog = null }
        "captions" -> RadioDialog("Sprache der Untertitel", captionLanguages, s.captionLang, { dialog = null }) { v ->
            Library.updateSettings { it.copy(captionLang = v) }
        }
        "twitch-language" -> RadioDialog("Beliebte Twitch-Streams", twitchLanguages, s.twitchLanguage, { dialog = null }) { v ->
            Library.updateSettings { it.copy(twitchLanguage = v) }
        }
        "twitch-proxy" -> RadioDialog("Werbefreier Proxy", proxyModes, s.twitchProxyMode, { dialog = null }) { v ->
            Library.updateSettings { it.copy(twitchProxyMode = v) }
        }
        "twitch-proxy-url" -> {
            var text by remember { mutableStateOf(s.twitchProxyUrl) }
            AlertDialog(
                onDismissRequest = { dialog = null },
                title = { Text("Proxy-Adressen") },
                text = {
                    Column {
                        Text(
                            "Leer: luminous.dev. Mehrere mit Leerzeichen trennen. https://… ist ein Playlist-Proxy („{channel}“ steht für den Kanal, sonst …/live/<kanal>); httpproxy://[user:pass@]host:port ist ein HTTP-Proxy für alle Playlists (z. B. TTV LOL PRO v2 oder ein eigener) – das Video kommt immer direkt.",
                            fontSize = 13.sp,
                            color = Yt.colors.textSecondary,
                        )
                        Spacer(Modifier.width(8.dp))
                        OutlinedTextField(
                            value = text,
                            onValueChange = { text = it.take(500) },
                            placeholder = { Text("httpproxy://host:port oder https://eu.luminous.dev") },
                            modifier = Modifier.fillMaxWidth().padding(top = 8.dp),
                        )
                    }
                },
                confirmButton = {
                    TextButton(onClick = {
                        dialog = null
                        // nur https://- und httpproxy://-Adressen behalten (wie der Werbeblocker sie liest)
                        val clean = text.split(Regex("[\\s,;]+")).filter { Regex("^(https|httpproxy)://[^/\\s]+", RegexOption.IGNORE_CASE).containsMatchIn(it) }.joinToString(" ")
                        Library.updateSettings { it.copy(twitchProxyUrl = clean) }
                    }) { Text("Speichern") }
                },
                dismissButton = { TextButton(onClick = { dialog = null }) { Text("Abbrechen") } },
            )
        }
        "twitch-logout" -> AlertDialog(
            onDismissRequest = { dialog = null },
            title = { Text("Bei Twitch abmelden?") },
            text = { Text("Gefolgte Kanäle bleiben auf dem Handy. Chat schreiben geht dann nicht mehr.") },
            confirmButton = {
                TextButton(onClick = {
                    dialog = null
                    scope.launch { TwitchAccount.logout() }
                }) { Text("Abmelden") }
            },
            dismissButton = { TextButton(onClick = { dialog = null }) { Text("Abbrechen") } },
        )
        "clear-history" -> AlertDialog(
            onDismissRequest = { dialog = null },
            title = { Text("Verlauf löschen?") },
            text = { Text("Alle angesehenen Videos und Wiedergabepositionen werden entfernt.") },
            confirmButton = {
                TextButton(onClick = {
                    Library.clearHistory()
                    dialog = null
                }) { Text("Löschen") }
            },
            dismissButton = { TextButton(onClick = { dialog = null }) { Text("Abbrechen") } },
        )
    }
}

@Composable
private fun Header(title: String) {
    Column {
        HorizontalDivider(Modifier.padding(top = 8.dp), color = Yt.colors.divider)
        Text(
            title,
            fontSize = 14.sp,
            fontWeight = FontWeight.Medium,
            color = YtColors.Red,
            modifier = Modifier.padding(start = 16.dp, top = 16.dp, bottom = 4.dp),
        )
    }
}

@Composable
private fun SwitchRow(title: String, subtitle: String?, checked: Boolean, onChange: (Boolean) -> Unit) {
    Row(
        Modifier
            .fillMaxWidth()
            .clickable { onChange(!checked) }
            .padding(horizontal = 16.dp, vertical = 12.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(Modifier.weight(1f)) {
            Text(title, fontSize = 15.sp, color = Yt.colors.text)
            if (subtitle != null) Text(subtitle, fontSize = 13.sp, color = Yt.colors.textSecondary)
        }
        Spacer(Modifier.width(12.dp))
        Switch(
            checked = checked,
            onCheckedChange = onChange,
            colors = SwitchDefaults.colors(checkedTrackColor = YtColors.Red),
        )
    }
}

@Composable
private fun ChoiceRow(title: String, value: String, onClick: () -> Unit) {
    Column(
        Modifier
            .fillMaxWidth()
            .clickable(onClick = onClick)
            .padding(horizontal = 16.dp, vertical = 12.dp),
    ) {
        Text(title, fontSize = 15.sp, color = Yt.colors.text)
        Text(value, fontSize = 13.sp, color = Yt.colors.textSecondary)
    }
}

@Composable
private fun <T> RadioDialog(
    title: String,
    options: Map<T, String>,
    selected: T,
    onDismiss: () -> Unit,
    onSelect: (T) -> Unit,
) {
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(title) },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState())) {
                options.forEach { (value, label) ->
                    Row(
                        Modifier
                            .fillMaxWidth()
                            .clickable {
                                onSelect(value)
                                onDismiss()
                            }
                            .padding(vertical = 4.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        RadioButton(
                            selected = value == selected,
                            onClick = {
                                onSelect(value)
                                onDismiss()
                            },
                            colors = RadioButtonDefaults.colors(selectedColor = YtColors.Red),
                        )
                        Text(label)
                    }
                }
            }
        },
        confirmButton = { TextButton(onClick = onDismiss) { Text("Abbrechen") } },
    )
}

@Composable
private fun SponsorDialog(selected: Set<String>, onDismiss: () -> Unit) {
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("Überspringen") },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState())) {
                SponsorBlock.categories.forEach { (key, label) ->
                    val on = key in selected
                    Row(
                        Modifier
                            .fillMaxWidth()
                            .clickable {
                                Library.updateSettings { s ->
                                    s.copy(sponsorCategories = if (on) s.sponsorCategories - key else s.sponsorCategories + key)
                                }
                            },
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Checkbox(
                            checked = on,
                            onCheckedChange = { checked ->
                                Library.updateSettings { s ->
                                    s.copy(sponsorCategories = if (checked) s.sponsorCategories + key else s.sponsorCategories - key)
                                }
                            },
                            colors = CheckboxDefaults.colors(checkedColor = YtColors.Red),
                        )
                        Text(label)
                    }
                }
            }
        },
        confirmButton = { TextButton(onClick = onDismiss) { Text("Fertig") } },
    )
}
