# 📱 GX Tube – YouTube und Twitch ohne Werbung (Android)

Android-App, die aussieht und sich bedient wie die YouTube-App – nur **ohne Werbung**.
Gleiche Idee wie der Desktop-Browser [AdBlock Browser GX](https://github.com/abilas-sivarajah/adblock-browser-gx)
und die Erweiterung [AdBlock GX](https://github.com/abilas-sivarajah/adblock-gx-extension), diesmal fürs Handy.

Statt die YouTube-Seite zu laden und Werbung herauszufiltern, holt GX Tube die Videos **direkt**
über [NewPipe Extractor](https://github.com/TeamNewPipe/NewPipeExtractor) (dieselbe Technik wie NewPipe).
Die Werbedaten von YouTube werden gar nicht erst geladen – es gibt also auch keine Wartezeit
anstelle der Werbung, wie sie im Browser vorkommen kann.

Oben neben dem Logo schaltest du auf **Twitch** um: Live-Streams, vergangene Streams (VODs), Kategorien
und Chat – die Werbung entfernt der Twitch-Werbeblocker aus [AdBlock GX](https://github.com/abilas-sivarajah/adblock-gx-extension).

---

## 📲 Installieren

1. Auf dem Handy **[Releases → neueste Version](https://github.com/abilas-sivarajah/adblock-tube-gx/releases/latest)** öffnen.
2. `GXTube-….apk` herunterladen und öffnen.
3. Android fragt beim ersten Mal, ob der Browser Apps installieren darf → **erlauben**.

Jeder Push auf `main` baut automatisch eine neue Version (GitHub Actions).

**Updates:** Ab Version 0.1.5 sucht GX Tube beim Öffnen selbst nach einer neuen Version (höchstens alle
15 Minuten) und installiert sie mit einem Tipp – ohne Browser. Beim ersten Mal einmalig erlauben, dass
GX Tube Apps installieren darf. „Später“ fragt erst nach 12 Stunden wieder. Abschaltbar und manuell
auslösbar unter Einstellungen → Über. Abos, Verlauf und Einstellungen bleiben erhalten (alle Versionen
sind mit demselben Schlüssel signiert, siehe unten).

Voraussetzung: Android 8.0 oder neuer.

## 🌟 Funktionen

| | |
|---|---|
| **Keine Werbung** | Keine Videowerbung, keine Banner, keine „Werbeblocker“-Hinweise |
| **SponsorBlock** | Gesponserte Abschnitte *im* Video („Dieses Video wird präsentiert von …“) werden punktgenau übersprungen, auf dem Fortschrittsbalken grün markiert – mit **„Rückgängig“** im Hinweis. Als „stumm“ markierte Abschnitte werden stumm geschaltet (gelb), dazu **Highlight** (◆ und Knopf „Highlight“), Hinweis „Gesponsertes Video“ und Kapitel aus SponsorBlock, wenn YouTube keine hat. Kategorien einstellbar. |
| **Hintergrundwiedergabe** | Ton läuft weiter bei gesperrtem Bildschirm oder in anderen Apps, mit Steuerung in Benachrichtigung und Sperrbildschirm (bei YouTube nur mit Premium) |
| **Bild-im-Bild** | Video läuft im kleinen Fenster weiter, wenn du zum Startbildschirm wechselst |
| **Startseite** | Mischung aus Videos ähnlich zu dem, was du geschaut hast, neuen Videos deiner Abos und Trends. Kategorien: Musik, Gaming, Live, Filme & Trailer, Podcasts. Shorts-Leiste. Beim Laden graue Platzhalter mit Glanz wie in der YouTube-App; auf Tablets und im Querformat als Raster mit runden Karten. Video-Menü (⋮) als Blatt von unten, Seitenwechsel mit sanften Übergängen |
| **Shorts** | Vollbild zum Hochwischen, Endlosschleife, Mag ich, Kommentare, Teilen, Abonnieren, schwarze Leiste unten, oben Suche und ⋮-Menü (**Kein Interesse** springt weiter, neue Shorts laden), **Zeitleiste zum Ziehen** mit großer Zeitanzeige; die nächsten Shorts sind vorab geladen – oder in den Einstellungen **komplett ausschalten** (Tab, Startseite, Abos, Suche, Kanäle, ähnliche Videos) |
| **Abos** | Kanäle abonnieren, Abo-Feed mit „Heute“, „Diese Woche“, „Nicht angesehen“. **Import aus Google Takeout** (ZIP/CSV) und NewPipe, Export als JSON |
| **Video-Seite** | Mini-Player (nach unten wischen), Vollbild beim Drehen, Doppeltippen ±10 s (heller Bogen mit Sekunden), Qualität **automatisch** (passt sich der Leitung an) oder fest bis 4K – **Qualität, Untertitel und Tonspur wechseln ohne Neuladen**, VP9 bevorzugt, wenn das Handy es in Hardware kann –, Geschwindigkeit, Wiederholen, **Schlaf-Timer** (15–120 Minuten oder am Ende des Videos, auch im Hintergrund und beim Streamen auf den PC), **Untertitel** (CC, auf Wunsch automatisch in deiner Sprache), **Tonspur** (Original ist Standard, Synchronfassungen wählbar), **Kapitel** (Kacheln unter dem Video, Lücken im Balken, Name neben der Zeit – antippen öffnet die Kapitelliste), **Vorschaubilder** beim Spulen. Beschreibung, Kapitel und **Kommentare** (Top oder Neueste, Antworten nachladen) öffnen sich unter dem Video, das weiterläuft. Ähnliche Videos, Autoplay (das nächste Video ist vorab geladen), **„Zurück“ im Player** geht zum vorher gesehenen Video – auch nach einem angetippten Vorschlag |
| **Gesten** | Gedrückt halten = 2×, im Hochformat nach oben wischen = Vollbild. Im Vollbild: links wischen Helligkeit, rechts Lautstärke, nach unten = Vollbild verlassen, zwei Finger = Zoom, Schloss sperrt den Bildschirm |
| **Live** | YouTube-Livestreams bis zu einer Stunde zurückspulen, **„● LIVE“** springt wieder an den Live-Rand, Qualität wählbar |
| **Ambient-Modus** | Im dunklen Design leuchten die Farben des Videos weich unter dem Player – wie in der YouTube-App (abschaltbar unter Einstellungen → Design) |
| **Community (freiwillig)** | **DeArrow**: Titel und Vorschaubilder ohne Clickbait. **Dislikes anzeigen** (Return YouTube Dislike). Beide unter Einstellungen → Community, standardmäßig aus |
| **Originaltitel** | Videotitel stehen immer so da, wie der Kanal sie geschrieben hat – nicht in YouTubes Übersetzung |
| **Zurück & Weiter** | „Zurück“ führt zum Video davor, auch nach einem angetippten Vorschlag – im Player, in der Benachrichtigung und auf dem Sperrbildschirm. Playlists laufen ganz durch (bis 2000 Videos), Gelöschtes und Privates wird übersprungen |
| **Suche** | Vorschläge, Suchverlauf, Filter (Videos, Kanäle, Playlists), „Meintest du …“ |
| **Kanäle & Playlists** | Banner, @Name, Abonnenten und Videozahl, Abonnieren, wischbare Reiter (Videos, Shorts, Live, Playlists) mit Sortierung **Neueste / Beliebt / Älteste**, der Kopf klappt beim Scrollen ein. „Alle abspielen“, Zufallsmix |
| **Du** | Verlauf mit rotem Fortschrittsbalken („Weiter ansehen“) und **Suche**, Später ansehen (mit „Gesehene entfernen“), Videos mit „Mag ich“ |
| **Google-Konto (freiwillig)** | Anmelden unter **Du → Mit Google anmelden**: deine echte YouTube-Startseite, Abos aus dem Konto, Verlauf / Später ansehen / „Mag ich“ von YouTube; Abonnieren, Liken und Speichern landen im Konto. Videos laufen trotzdem ohne Werbung. |
| **Auf PC streamen** | Wie „Auf dem Fernseher abspielen“ bei YouTube: oben auf das Streamen-Symbol tippen, PC auswählen – Videos laufen dann werbefrei auf dem PC mit [GX Tube Desktop](https://github.com/abilas-sivarajah/adblock-tube-gx-desktop). Das Handy wird zur Fernbedienung (Pause, Springen, Weiter, Lautstärke über die Lautstärketasten, Warteschlange „Als Nächstes abspielen“), auch aus der Benachrichtigung und dem Sperrbildschirm. Siehe unten. |
| **Twitch** | Umschalter oben (YouTube \| Twitch): Startseite mit gefolgten Live-Kanälen, beliebten Streams (Deutsch/Englisch/alle) und Kategorien, Tab **„Folge ich“**, **Favoriten** mit Stern (eigene Rubrik ganz oben auf der Startseite und unter „Folge ich“, nur auf dem Handy), **Suche wie auf twitch.tv** (Vorschläge beim Tippen: Kanäle mit Bild – live mit Spiel und Zuschauern –, Kategorien und Suchbegriffe; Ergebnisse mit Kategorien, Kanälen, Live-Kanälen mit passendem Tag wie „deutsch“ und vergangenen Videos), **Stream-Karten wie in der Twitch-App** (LIVE-Ecke, Zuschauer, Kategorie und Tags zum Antippen), Kanalseiten mit Reitern **Videos** (Übertragungen, Highlights, Uploads), **Clips**, **Zeitplan** und **Über** (Panels), **Chat** unter Live-Streams wie in der Twitch-App mit **Raid, Vorhersagen, Umfragen und angepinnter Nachricht** darüber (Befehle, Antworten, Emote-Auswahl mit Suche, siehe unten), **Chat-Wiedergabe** bei VODs, eigener Suchverlauf, Qualität wählbar (auf Wunsch bis 1440p), **ohne Werbung** (siehe unten), auch **auf den PC streamen** |
| **Links öffnen** | YouTube-Links aus anderen Apps über „Teilen → GX Tube“ öffnen (auch `youtu.be`, Shorts, Kanäle, Playlists, `?t=` Zeitstempel) |
| **Design** | Wie die YouTube-App, hell/dunkel/**schwarz für OLED-Displays** (folgt dem System oder fest einstellbar), Ambient-Modus im dunklen Design |

Ohne Anmeldung liegen Abos, Verlauf, Likes und Einstellungen nur auf dem Handy (`files/library.json`).
Mit Anmeldung speichert GX Tube nur die youtube.com-Cookies (`files/account.json`, nicht dein Passwort)
und schickt Abonnieren / „Mag ich“ / „Später ansehen“ zusätzlich an dein Konto.

## 🔁 YouTube-Abos übernehmen

1. Im Browser [takeout.google.com](https://takeout.google.com) öffnen.
2. **Alle abwählen**, dann nur **YouTube und YouTube Music** auswählen.
3. Bei „Alle YouTube-Daten enthalten“ nur **Abos** anhaken → Export erstellen → ZIP herunterladen.
4. In GX Tube: **Du → Abos importieren** → ZIP-Datei (oder `subscriptions.csv`) auswählen.

## 🖥️ Auf den PC streamen

1. Auf dem PC **[GX Tube Desktop](https://github.com/abilas-sivarajah/adblock-tube-gx-desktop/releases/latest)** installieren und starten
   (Windows, Linux, macOS). Unter Windows beim ersten Start den Zugriff für **private Netzwerke** erlauben.
2. Handy und PC ins selbe WLAN.
3. In GX Tube oben (oder im Player) auf das **Streamen-Symbol** tippen und den PC auswählen.
   Wird er nicht gefunden: **„Per Adresse verbinden“** und die Adresse eingeben, die GX Tube Desktop anzeigt.
4. Ab jetzt läuft jedes Video, das du antippst, auf dem PC. Läuft beim Verbinden schon ein Video auf dem Handy,
   geht es auf dem PC an derselben Stelle weiter.

Im Video-Menü (⋮) gibt es beim Streamen **„Als Nächstes abspielen“** und **„Zur Warteschlange hinzufügen“**.
Über das Streamen-Symbol: Lautstärke am PC, **„Auf dem Handy weiterschauen“** (hält am PC an und macht hier weiter)
oder **„Verbindung trennen“** (das Video läuft am PC weiter). Shorts laufen immer auf dem Handy.
Dort lässt sich auch der **Twitch-Chat am PC** ein-/ausblenden (er startet ausgeblendet; bei Twitch-Streams auch
über den Chat-Knopf unter dem Stream) und der **PC neu starten oder herunterfahren** – nach einer Rückfrage, sofort
und erzwungen (offene Programme werden ohne Nachfrage geschlossen). Nach einem Neustart verbindet sich die App
von selbst wieder, sobald GX Tube Desktop läuft (dafür dort „Mit dem Computer starten“ einschalten). Am PC lässt
sich das Ausschalten vom Handy in den Einstellungen abschalten.
Wurde die App beim Streamen geschlossen, verbindet sie sich beim nächsten Öffnen von selbst wieder (innerhalb von 12 Stunden).

Technisch: Suche per UDP-Broadcast (Port 8766), Steuerung per WebSocket (Port 8765), nur im lokalen Netz –
Protokoll: [PROTOCOL.md](https://github.com/abilas-sivarajah/adblock-tube-gx-desktop/blob/main/PROTOCOL.md).

## 🟣 Twitch

- **Werbung:** Twitch schneidet die Werbung in den Stream. Der Werbeblocker aus AdBlock GX (hier in Kotlin für
  ExoPlayer) überspringt eine Werbepause: Der Stream läuft über eine zweite, werbefreie Twitch-Sitzung weiter –
  sofort in 360p (zwei getrennte Sitzungen als Android- und iOS-App), dann wieder in voller Qualität – und kehrt
  danach zum eigenen Stream zurück: sobald dort wieder Live-Stücke kommen, auch wenn Twitch die Werbung noch
  minutenlang in der Playlist stehen lässt (nach einer Start-Werbung). Zeigt Twitch in allen Sitzungen
  Werbung, läuft der Stream **zeitversetzt aus der laufenden Aufzeichnung** weiter und holt den Rückstand nach der
  Pause wieder auf. Nur wenn der Kanal keine Aufzeichnung speichert, kommt ein schwarzes Bild („Twitch zeigt gerade überall Werbung – noch ca.
  N s“) – nie über echten Live-Stücken, wenn nur die Markierung der Werbung in der Playlist steht.
  Zuerst wird die Werbung per Ad-Spoofing als „gesehen“ gemeldet – oft endet die Pause dann sofort ohne Wechsel.
  Abschaltbar unter Einstellungen → Twitch („Werbung als gesehen melden“).
- **Kein Dauer-Ladekreis:** Bleibt das Bild eines Live-Streams 10 s stehen, lädt GX Tube ihn von selbst neu.
- **Ersatz-Sitzungen vorgewärmt und gehalten:** Kurz nach dem Start öffnet GX Tube die ersten Ersatz-Sitzungen und hält
  sie außerhalb der Werbepausen sanft wach – ihre eigene Start-Werbung ist dann vor der ersten Werbepause vorbei. Eine
  Ersatz-Sitzung mit kurzer eigener Werbung bleibt offen und wird alle 2,5 s erneut geprüft; erst nach 35 s Werbung
  bekommt sie eine neue Geräte-ID. Player-Typen (Stand 12/2026): `channel_home_live`, `dashboard`, `mobile_feed`
  (Android), `popout`, `site` (Android-App, iOS), `mobile_web`, TV-App, `frontpage`, `embed` und die 360p-Brücken.
- **Werbefreier Proxy (Notlösung):** Zeigt Twitch in *allen* eigenen Sitzungen Werbung, fragt GX Tube als letzte
  Möglichkeit einen Playlist-Proxy in einem Land ohne Twitch-Werbung (Standard: luminous.dev, eigene Adressen
  möglich). Es gewinnt der erste Proxy, dessen Playlist *gerade keine Werbung* hat; einer mit Werbung pausiert allein,
  die anderen übernehmen sofort. Kam schon ein schwarzes Bild, wird der Proxy gleich bei der nächsten Abfrage mitgefragt. Auch ein **HTTP-Proxy** geht: `httpproxy://[user:pass@]host:port` (z. B. TTV LOL PRO v2
  oder ein eigener) – über ihn laufen das anonyme Token, die Master- und jede Media-Playlist. Über einen Proxy laufen
  **nur die Playlists** – das Video, dein Konto, Cookies und Geräte-IDs nie; er sieht aber, welchen Kanal du schaust.
  Einstellbar unter Einstellungen → Twitch: **Als Notlösung** (Standard), **Immer** oder **Aus**.
- **Höhere Qualität (bis 1440p, HEVC/AV1):** Schalter unter Einstellungen → Twitch (standardmäßig aus) für Streams mit
  Enhanced Broadcasting – wenn das Handy HEVC oder AV1 kann. Live läuft etwa 4 s hinter der Live-Kante.
- **Chat:** Mitlesen geht ohne Konto. Zum **Schreiben** unter Einstellungen → Twitch (oder direkt im Chat)
  **bei Twitch anmelden** – wie bei Twitch auf dem Fernseher: „Hier in der App anmelden“ (der Code ist schon
  eingetragen) oder auf einem anderen Gerät `twitch.tv/activate` öffnen und den Code eingeben.
  GX Tube bekommt dein Passwort nie; das Token bleibt nur auf dem Handy (`files/twitch-account.json`).
- **Chat wie in der Twitch-App:** Abzeichen als Bilder, Emotes von Twitch, 7TV, BTTV und FFZ, **Emote-Auswahl**
  (Smiley-Knopf, mit **Suche** und Reitern Zuletzt / Kanal / Twitch / Global), **Antworten** auf Nachrichten, **@-Erwähnungen** mit Namensvorschlägen beim Tippen, `:kek` schlägt
  Emotes vor, **`/`-Befehle** mit Vorschlägen und Erklärung (`/me`, `/color`, `/w`, `/block` …, für Moderatoren
  `/ban`, `/timeout`, `/slow`, `/announce`, `/shoutout` …, für Streamer `/raid`, `/mod`, `/vip`, `/marker` …).
  Nachricht antippen → **Profilkarte** (Konto-Alter, Erwähnen, Flüstern, Kopieren, Nachrichten des Nutzers, als Mod
  löschen/Timeout/Bann). Links sind antippbar, Ankündigungen, Abos, Raids und erste Nachrichten sind hervorgehoben,
  Chat-Modi (langsam, nur Follower/Abos/Emotes) stehen oben, im langsamen Modus läuft ein Countdown. Beim Öffnen
  kommen die letzten Nachrichten (über recent-messages.robotty.de, abschaltbar), optional mit Uhrzeit.
  Im **Querformat** zeigt der Chat-Knopf oben im Player den Chat rechts neben dem Video – oder **halbtransparent über
  dem Video** (Knopf im Chat-Kopf bzw. Einstellungen → Twitch → „Chat über dem Video“); dann nutzt er die volle Höhe,
  sobald die Player-Leisten verschwinden.
- **Über dem Chat wie auf twitch.tv:** **Raid** mit Ziel, Zuschauern und Countdown („Jetzt mit“ / „Nein danke“ –
  startet der Raid, geht GX Tube mit, außer du hast abgelehnt), **Vorhersagen** (Balken mit Anteilen, aufklappbar mit
  Punkten, Personen, Quoten und Gewinner), **Umfragen** (Anteile und Restzeit) und die **angepinnte Nachricht**.
  Alles ohne Anmeldung; jede Karte lässt sich zuklappen oder ausblenden, beim Schreiben machen sie Platz.
- **Chat-Wiedergabe bei VODs:** Unter vergangenen Streams läuft der Chat passend zur Stelle im Video mit
  (Reiter „Chat-Wiedergabe“ | „Weitere Videos“, im Querformat neben dem Video).
- **Kanalseite:** Kopf mit Banner, Live-Ring und „Zuletzt live …“ bzw. „Nächster Stream …“; läuft der Kanal, steht der
  Stream oben. Reiter **Videos** (filterbar: Übertragungen, Highlights, Uploads), **Clips**, **Zeitplan** (mit abgesagten
  Terminen) und **Über** (Beschreibung und Panels mit antippbaren Links).
- **Clips:** Reiter „Clips“ auf jeder Kanalseite (24 Stunden, 7 Tage, 30 Tage, alle). „Ganzen Stream ansehen“
  springt an die Stelle im VOD. Geteilte Clip-Links (`clips.twitch.tv/…`) öffnen direkt.
- **Suchverlauf:** Twitch hat einen eigenen Suchverlauf, getrennt von YouTube.
  Für die Mod- und Streamer-Befehle braucht GX Tube mehr Rechte als früher: wer vorher angemeldet war, meldet sich
  dafür einmal ab und neu an.
- **Folgen** speichert den Kanal auf dem Handy, angemeldet auch in deinem Twitch-Konto; deine gefolgten
  Kanäle aus dem Konto kommen beim Anmelden dazu.
- **Auf den PC streamen** geht wie bei YouTube (GX Tube Desktop ab 0.1.18) – der Chat bleibt auf dem Handy.
- Twitch-Links lassen sich über „Teilen → GX Tube“ öffnen (`twitch.tv/<kanal>`, `twitch.tv/videos/<id>`).

## ⚠️ Grenzen

- **Google-Anmeldung ist inoffiziell** (wie bei Grayjay oder Metrolist): Google erlaubt Apps von Dritten
  das eigentlich nicht. Sperren sind selten, aber möglich – wer sicher gehen will, nimmt ein Zweitkonto.
  Kommentieren, altersbeschränkte Videos und das Melden des Verlaufs an YouTube gehen (noch) nicht.
- YouTube ändert regelmäßig seine Schnittstellen. Wenn Videos plötzlich nicht mehr laden, hilft meist
  eine neuere Version von NewPipe Extractor (`gradle/libs.versions.toml` → `newpipeExtractor` auf den
  Stand von NewPipe setzen) – dann baut GitHub automatisch eine neue APK.
- Hält YouTube dein Netz für einen Bot („Sign in to confirm you're not a bot“ – oft bei Mobilfunk, VPN oder
  vielen Geräten hinter einer IP), fragt GX Tube das Video automatisch noch einmal über einen zweiten
  YouTube-Client an (`IOS_PRODUCER`, bis 1080p, dann ohne Untertitel). Meist sperrt YouTube dann aber das
  ganze Netz für alles ohne Anmeldung. Bist du mit Google angemeldet, fragt GX Tube zuletzt als
  YouTube-TV-App mit deinem Konto (wie yt-dlp mit Cookies) – nur in diesem Fall, sonst laden Videos weiter
  ohne Konto. Die Stream-Adressen der TV-App sind verschlüsselt; die löst der Löser von yt-dlp
  ([yt-dlp-ejs](https://github.com/yt-dlp/ejs)) in einer unsichtbaren WebView ohne Netz. Beim ersten Video
  dauert das ein paar Sekunden länger. Ohne Anmeldung zeigt die Meldung „YouTube blockiert gerade anonyme
  Zugriffe“ einen Knopf „Mit Google anmelden“; danach lädt das Video von selbst neu. Sonst hilft warten oder
  zwischen WLAN und mobilen Daten wechseln.
- Die Trends-Seite gibt es bei YouTube seit Juli 2025 nicht mehr; die Kategorien kommen aus den
  Bereichs-Charts (Musik, Gaming, Filme, Podcasts, Live).

## 🛠️ Selbst bauen

Braucht JDK 17+ und das Android SDK (oder Android Studio):

```bash
git clone https://github.com/abilas-sivarajah/adblock-tube-gx
cd adblock-tube-gx
./gradlew assembleRelease      # → app/build/outputs/apk/release/app-release.apk
./gradlew testDebugUnitTest    # Unit-Tests
GXTUBE_ONLINE_TESTS=1 ./gradlew testDebugUnitTest --tests '*OnlineSmokeTest'   # prüft gegen echtes YouTube
GXTUBE_ONLINE_TESTS=1 ./gradlew testDebugUnitTest --tests '*TwitchAdBlockTest'  # Werbeblocker mit echtem Twitch-Stream
GXTUBE_ONLINE_TESTS=1 ./gradlew testDebugUnitTest --tests '*TwitchAdBreakOnlineTest'  # stellt Werbepausen auf echten Streams nach (MPEG-TS und fMP4, ohne Player)
```

**Signierung:** Ohne weitere Angaben wird mit `signing/gxtube.jks` signiert (liegt bewusst im Repo,
damit jede Version über die vorherige installiert werden kann). Für einen eigenen, geheimen Schlüssel
die Umgebungsvariablen `GXTUBE_KEYSTORE`, `GXTUBE_KEYSTORE_PASSWORD`, `GXTUBE_KEY_ALIAS`,
`GXTUBE_KEY_PASSWORD` setzen (z. B. als GitHub-Secrets im Workflow). Achtung: Ein Schlüsselwechsel
bedeutet einmal deinstallieren (vorher Abos exportieren).

## 🧩 Technik

| | |
|---|---|
| Oberfläche | Kotlin, Jetpack Compose, Material 3 (eigenes YouTube-Farbschema) |
| YouTube-Daten | NewPipe Extractor (Startseite, Suche, Videos, Kanäle, Kommentare, RSS-Feeds der Abos) |
| Player | Media3 ExoPlayer: Video- und Tonspur getrennt als DASH (aus NewPipe übernommen). Alle Qualitätsstufen eines Codecs, alle Tonspuren und Untertitel stecken in einer Quelle: automatisch wählt ExoPlayer nach Leitung, eine feste Qualität setzt eine eigene Spurauswahl (`player/QualitySelection.kt`) – Wechsel ohne Neuladen. Untertitel (TTML/WebVTT) werden erst beim Wählen geladen und selbst gezeichnet; Live-Streams per HLS mit Rückspul-Fenster. Release-Build mit R8 (APK rund 4,7 MB) |
| Ambient-Modus | Jede Sekunde ein winziges Bild (32×18) per `PixelCopy` vom Video, weich vergrößert und überblendet (`ui/watch/Ambient.kt`) |
| Hintergrund | Media3 `MediaSessionService` (Benachrichtigung, Sperrbildschirm, Kopfhörer-Tasten); im Hintergrund wird nur der Ton geladen |
| Bilder | Coil 3 |
| Werbung im Video | SponsorBlock-API (Abfrage über Hash-Präfix, die Video-ID bleibt privat), parallel zum Stream geladen; Überspringen über Player-Nachrichten genau am Abschnittsanfang |
| Abos | RSS-Feeds der Kanäle; fallen sie aus, höchstens 25 Kanäle pro Aktualisierung über ihren Videos-Tab |
| Titel | NewPipe fragt YouTube auf Englisch, Listen enthalten dann übersetzte Titel. Das Original kommt je Kachel aus YouTubes oEmbed-Auskunft, ohne Konto und Cookies (`data/OriginalTitles.kt`) |
| Community | DeArrow (Titel über Hash-Präfix, Vorschaubilder vom DeArrow-Server) und Return YouTube Dislike – nur wenn eingeschaltet |
| Twitch | GraphQL-Abfragen wie twitch.tv (ohne Konto mit der Kennung der Fernseher-App), HLS über `usher.ttvnw.net`. Werbeblocker `twitch/TwitchAdBlock.kt`: Kotlin-Fassung von `twitch_worker.js` aus AdBlock GX (Techniken nach [TTV-AB](https://github.com/GosuDRM/TTV-AB), MIT) – eine ExoPlayer-Datenquelle schreibt die Playlists um; werbefreier Proxy nur als Notlösung (nur Playlists mit Twitch-Adressen, ohne Anmeldung, Cookies und Geräte-IDs). Chat über IRC-WebSocket; Raid, Vorhersagen, Umfragen und angepinnte Nachricht über Twitchs Echtzeit-Dienst Hermes (ersatzweise PubSub, `twitch/TwitchEvents.kt`), ohne Anmeldung. Anmeldung per OAuth-Geräteanmeldung (twitch.tv/activate) |

## 📁 Projektstruktur

```
app/src/main/java/de/abilas/gxtube/
├── GxTubeApp.kt / MainActivity.kt   # Start, Links aus anderen Apps, Bild-im-Bild, Vollbild-Drehung
├── data/
│   ├── YouTubeRepo.kt               # alle YouTube-Abfragen (NewPipe Extractor)
│   ├── Feeds.kt                     # Abo-Feed, Startseiten-Mix, Shorts
│   ├── Library.kt                   # Abos, Verlauf, Später ansehen, Likes, Einstellungen (lokal)
│   ├── YtJson.kt / CommentSort.kt   # YouTube-Antworten lesen: Kanal-Kopf und -Sortierung, Kommentar-Sortierung
│   ├── Account.kt / Sync.kt         # freiwillige Google-Anmeldung, Abgleich mit dem Konto
│   ├── PlayerFallback.kt            # Bot-Sperre: zweiter Client, zuletzt TV-App mit Konto (PlayerScript.kt: Player-Skript)
│   ├── SponsorBlock.kt              # Überspringen, Stummschalten, Highlight, Kapitel
│   ├── Community.kt                 # DeArrow, Return YouTube Dislike (freiwillig)
│   ├── Http.kt / Models.kt
├── twitch/                          # Twitch: Abfragen, Werbeblocker (ExoPlayer-Datenquelle), Chat, Raid/Vorhersagen/Umfragen, Konto, Folgen
├── cast/                            # Auf den PC streamen (GX Tube Desktop)
│   ├── Cast.kt                      # Verbindung (WebSocket), Zustand und Warteschlange vom PC, Bedienung
│   ├── CastDiscovery.kt             # PCs im WLAN finden (UDP-Broadcast)
│   ├── CastProtocol.kt              # Nachrichten-Format
│   └── CastPlayer.kt                # Benachrichtigung/Sperrbildschirm + Lautstärketasten steuern den PC
├── player/
│   ├── PlayerController.kt          # ein Player für alles: Laden, Qualität, Autoplay, Fortschritt, Streamen
│   ├── StreamResolver.kt            # Streams → ExoPlayer-Quelle (DASH, automatische Qualität, Untertitel)
│   ├── WatchTrail.kt                # vorher gelaufene Videos für den Zurück-Knopf
│   ├── QualitySelection.kt          # feste Qualität und Tonspur ohne Neuladen
│   ├── YoutubeHttpDataSource.java   # aus NewPipe: passende Header/Parameter für YouTube-Streams
│   ├── SessionPlayer.kt             # Weiter/Zurück für Benachrichtigung und Sperrbildschirm
│   └── PlaybackService.kt           # Hintergrundwiedergabe + Benachrichtigung
└── ui/
    ├── App.kt                       # Navigation, untere Leiste
    ├── screens/                     # Startseite, Shorts, Abos, Du, Suche, Kanal, Playlist, Einstellungen
    ├── watch/                       # Video-Seite, Mini-Player, Bedienelemente und Gesten, Kommentare, Spul-Vorschau, Ambient-Modus
    ├── twitch/                      # Twitch-Startseite, Folge ich, Suche, Kategorie, Kanal, Chat mit Raid/Vorhersage/Umfrage, Anmeldung
    ├── cast/                        # Streamen-Symbol, Geräteauswahl, Anzeige "Wird auf … abgespielt"
    └── components/                  # Video- und Stream-Karten, Raster, Platzhalter, einklappender Kopf, Chips, Knöpfe …
```

## 📄 Lizenz

GPL-3.0 (wie NewPipe und NewPipe Extractor, von denen Teile übernommen sind).
`app/src/main/assets/ejs/` enthält yt-dlp-ejs 0.9.0 (Unlicense) mit astring (MIT) und meriyah (ISC); die
Lizenztexte stehen im Kopf von `lib.min.js` und in `LICENSE` daneben.
GX Tube ist ein privates Projekt und steht in keiner Verbindung zu YouTube, Google oder Twitch.
