package de.abilas.gxtube.ui.watch

import android.graphics.Bitmap
import android.os.Handler
import android.os.Looper
import android.view.PixelCopy
import android.view.SurfaceView
import android.view.TextureView
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.blur
import androidx.compose.ui.graphics.BlendMode
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ColorFilter
import androidx.compose.ui.graphics.ColorMatrix
import androidx.compose.ui.graphics.CompositingStrategy
import androidx.compose.ui.graphics.FilterQuality
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import androidx.media3.ui.PlayerView
import de.abilas.gxtube.player.PlayerController
import kotlinx.coroutines.delay
import kotlinx.coroutines.suspendCancellableCoroutine
import java.lang.ref.WeakReference
import kotlin.coroutines.resume
import kotlin.math.roundToInt

/**
 * Ambient-Modus wie in der YouTube-App (dunkles Design): Die Farben des Videos leuchten weich unter dem Player.
 * Dafür wird regelmäßig ein winziges Bild (32×18) vom Video kopiert – stark vergrößert ergibt das von selbst
 * einen weichen Farbverlauf.
 */
object AmbientFrames {
    private const val W = 32
    private const val H = 18
    private var view: WeakReference<PlayerView>? = null

    /** Vom großen Player ([PlayerSurface]) gemeldet – Shorts und Mini-Player zählen nicht extra. */
    fun attach(v: PlayerView) {
        view = WeakReference(v)
    }

    fun detach(v: PlayerView) {
        if (view?.get() === v) view = null
    }

    /** Aktuelles Videobild verkleinert, oder null (kein Bild, Fläche noch nicht bereit, Kopieren fehlgeschlagen). */
    suspend fun grab(): Bitmap? {
        val v = view?.get() ?: return null
        val out = Bitmap.createBitmap(W, H, Bitmap.Config.ARGB_8888)
        return when (val surface = v.videoSurfaceView) {
            is SurfaceView -> {
                val holder = surface.holder
                if (!holder.surface.isValid || surface.width == 0) return null
                suspendCancellableCoroutine { cont ->
                    runCatching {
                        PixelCopy.request(surface, out, { result ->
                            if (cont.isActive) cont.resume(if (result == PixelCopy.SUCCESS) out else null)
                        }, Handler(Looper.getMainLooper()))
                    }.onFailure { if (cont.isActive) cont.resume(null) }
                }
            }
            is TextureView -> surface.getBitmap(out)
            else -> null
        }?.takeUnless { it.isAllBlack() }
    }

    /** Schwarzbild (Ladepause, Werbeblende) – dann lieber das alte Leuchten behalten. */
    private fun Bitmap.isAllBlack(): Boolean {
        val px = IntArray(width * height)
        getPixels(px, 0, width, 0, 0, width, height)
        return px.all { p -> ((p shr 16) and 0xFF) + ((p shr 8) and 0xFF) + (p and 0xFF) < 24 }
    }
}

/**
 * Leuchten unter dem Video: das Bild weich vergrößert, nach unten ausblendend.
 * Neue Bilder blenden langsam über (wie bei YouTube), solange das Video läuft.
 */
@Composable
fun AmbientGlow(modifier: Modifier = Modifier, strength: Float = 0.8f) {
    var current by remember { mutableStateOf<ImageBitmap?>(null) }
    var previous by remember { mutableStateOf<ImageBitmap?>(null) }
    val fade = remember { Animatable(1f) }
    val ps = rememberPlayerState()

    LaunchedEffect(Unit) {
        while (true) {
            // Unter verdeckter Werbung (Twitch) auch ihre Farben nicht zeigen
            if ((ps.isPlaying || current == null) && PlayerController.twitchCover.value == null) {
                AmbientFrames.grab()?.let { b ->
                    previous = current
                    current = b.asImageBitmap()
                    fade.snapTo(0f)
                    fade.animateTo(1f, tween(if (previous == null) 600 else 1400))
                }
            }
            delay(if (current == null) 400 else 1200)
        }
    }

    val image = current ?: return
    Canvas(
        modifier
            .blur(24.dp)
            .graphicsLayer { compositingStrategy = CompositingStrategy.Offscreen },
    ) {
        previous?.let { drawAmbient(it, strength * (1f - fade.value)) }
        drawAmbient(image, strength * fade.value)
        // Nach unten weich auslaufen lassen
        drawRect(
            Brush.verticalGradient(0f to Color.Black, 0.45f to Color.Black.copy(alpha = 0.75f), 1f to Color.Transparent),
            blendMode = BlendMode.DstIn,
        )
    }
}

/**
 * Etwas kräftigere Farben (verkleinert und gemittelt wirken sie sonst grau), aber gedämpft –
 * weiße Schrift darüber soll auch bei hellen Bildern lesbar bleiben.
 */
private val Saturate = ColorFilter.colorMatrix(
    ColorMatrix().apply {
        setToSaturation(1.6f)
        timesAssign(ColorMatrix().apply { setToScale(0.8f, 0.8f, 0.8f, 1f) })
    },
)

/** Unteren Teil des Bildes über die ganze Fläche ziehen – so setzt sich der Bildrand nach unten fort. */
private fun DrawScope.drawAmbient(image: ImageBitmap, alpha: Float) {
    if (alpha <= 0.01f) return
    val srcTop = image.height / 3
    drawImage(
        image,
        srcOffset = IntOffset(0, srcTop),
        srcSize = IntSize(image.width, image.height - srcTop),
        dstOffset = IntOffset.Zero,
        dstSize = IntSize(size.width.roundToInt(), size.height.roundToInt()),
        alpha = alpha.coerceIn(0f, 1f),
        colorFilter = Saturate,
        filterQuality = FilterQuality.Low,
    )
}
