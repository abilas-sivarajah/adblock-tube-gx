package de.abilas.gxtube.ui

import android.content.Context
import android.content.Intent
import android.net.Uri
import androidx.compose.runtime.Composable
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.LinkAnnotation
import androidx.compose.ui.text.LinkInteractionListener
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.TextLinkStyles
import androidx.compose.ui.text.fromHtml
import androidx.compose.ui.platform.LocalContext
import de.abilas.gxtube.data.VideoItem
import de.abilas.gxtube.data.isYouTubeUrl
import de.abilas.gxtube.data.startSecondsOf
import de.abilas.gxtube.data.videoIdOf
import de.abilas.gxtube.player.PlayerController
import org.schabi.newpipe.extractor.stream.Description


/**
 * Links in Beschreibungen/Kommentaren: YouTube-Links bleiben in GX Tube
 * (Zeitstempel springen im laufenden Video), alles andere öffnet den Browser.
 */
fun openLink(context: Context, nav: AppNav?, url: String) {
    // Nur YouTube: "/embed/…" oder "?v=…" gibt es auch auf anderen Seiten
    val youtube = isYouTubeUrl(url)
    val id = if (youtube) videoIdOf(url) else null
    val seconds = startSecondsOf(url)
    val current = PlayerController.now.value?.video?.id
    when {
        id != null && id == current && seconds != null -> PlayerController.seekTo(seconds * 1000)
        id != null -> PlayerController.play(VideoItem(id = id, title = ""), startMs = seconds?.times(1000))
        nav != null && youtube && (url.contains("youtube.com/@") || url.contains("youtube.com/channel/") ||
            url.contains("youtube.com/c/") || url.contains("youtube.com/user/")) -> nav.openChannel(url)
        nav != null && youtube && url.contains("youtube.com/playlist") -> nav.openPlaylist(url)
        else -> runCatching {
            context.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(url)).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        }
    }
}

@Composable
fun rememberLinkListener(): LinkInteractionListener {
    val context = LocalContext.current
    val nav = LocalNav.current
    return LinkInteractionListener { link ->
        val url = (link as? LinkAnnotation.Url)?.url ?: return@LinkInteractionListener
        openLink(context, nav, url)
    }
}

/**
 * Reiner Text, z. B. für die Kommentar-Vorschau unter dem Video: HTML-Tags weg, alle Entities aufgelöst
 * (früher stand dort "&nbsp;" im Text), Zeilenumbrüche und Leerraum zu einem Leerzeichen.
 */
fun Description.plainText(): String {
    val text = when (type()) {
        Description.Type.HTML -> AnnotatedString.fromHtml(content()).text
        else -> content()
    }
    return text.replace('\u00A0', ' ').replace(Regex("\\s+"), " ").trim()
}

fun Description.toAnnotated(linkColor: Color, listener: LinkInteractionListener?): AnnotatedString {
    val text = content()
    return when (type()) {
        Description.Type.HTML -> AnnotatedString.fromHtml(
            text,
            linkStyles = TextLinkStyles(style = SpanStyle(color = linkColor)),
            linkInteractionListener = listener,
        )
        else -> AnnotatedString(text)
    }
}
