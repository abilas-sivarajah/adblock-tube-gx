package de.abilas.gxtube

import android.app.Application
import coil3.ImageLoader
import coil3.PlatformContext
import coil3.SingletonImageLoader
import coil3.request.crossfade
import de.abilas.gxtube.cast.Cast
import de.abilas.gxtube.data.Account
import de.abilas.gxtube.data.Library
import de.abilas.gxtube.data.NewPipeDownloader
import de.abilas.gxtube.data.PlayerFallback
import de.abilas.gxtube.data.SubscriptionFeed
import de.abilas.gxtube.player.PlayerController
import de.abilas.gxtube.player.WebViewChallengeSolver
import de.abilas.gxtube.twitch.TwitchAccount
import de.abilas.gxtube.twitch.TwitchEvents
import de.abilas.gxtube.twitch.TwitchPlayer
import org.schabi.newpipe.extractor.NewPipe
import org.schabi.newpipe.extractor.services.youtube.YoutubeParsingHelper
import org.schabi.newpipe.extractor.localization.ContentCountry
import org.schabi.newpipe.extractor.localization.Localization

class GxTubeApp : Application(), SingletonImageLoader.Factory {

    override fun onCreate() {
        super.onCreate()
        Library.init(this)
        Account.init(this)
        TwitchAccount.init(this)
        TwitchPlayer.init(this)
        SubscriptionFeed.init(this)
        applyRegion()
        // Entschlüsselung der Stream-Adressen für den Weg mit Konto bei der Bot-Sperre (startet erst bei Bedarf)
        PlayerFallback.solver = WebViewChallengeSolver(this)
        PlayerController.init(this)
        TwitchEvents.init()
        Cast.init(this)
    }

    override fun newImageLoader(context: PlatformContext): ImageLoader =
        ImageLoader.Builder(context)
            .crossfade(true)
            .build()

    companion object {
        /** Sprache/Land für YouTube (Trends, Datumsangaben, Suchergebnisse). */
        fun applyRegion() {
            val s = Library.settings
            NewPipe.init(
                NewPipeDownloader.instance,
                Localization(s.language, s.country),
                ContentCountry(s.country),
            )
            // Cookie-Einverständnis wie nach "Cookies anpassen" auf youtube.com (SOCS=CAISAiAD) statt "alles
            // abgelehnt": Ohne liefert YouTube in der EU keine Mixe ("Mix – …") und manche YouTube-Music-Playlists
            YoutubeParsingHelper.setConsentAccepted(true)
        }
    }
}
