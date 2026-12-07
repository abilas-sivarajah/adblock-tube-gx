package de.abilas.gxtube.ui.components

import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.GridItemSpan
import androidx.compose.foundation.lazy.grid.LazyGridItemScope
import androidx.compose.foundation.lazy.grid.LazyGridScope
import androidx.compose.foundation.lazy.grid.LazyGridState
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.compositionLocalOf
import androidx.compose.runtime.getValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.composed
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawWithCache
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.graphics.lerp
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import de.abilas.gxtube.ui.theme.Yt

// ---------------------------------------------------------------- Platzhalter beim ersten Laden

/** Fläche mit wanderndem Glanz – wie die grauen Kästen der YouTube-App, solange noch nichts da ist. */
fun Modifier.shimmer(shape: Shape = RoundedCornerShape(6.dp)): Modifier = composed {
    val base = Yt.colors.chip
    val shine = lerp(base, Yt.colors.text, 0.06f)
    val t by rememberInfiniteTransition(label = "shimmer").animateFloat(
        initialValue = -1f,
        targetValue = 2f,
        animationSpec = infiniteRepeatable(tween(1300, easing = LinearEasing), RepeatMode.Restart),
        label = "shimmerOffset",
    )
    clip(shape).drawWithCache {
        val w = size.width.coerceAtLeast(1f)
        onDrawBehind {
            val x = t * w
            drawRect(
                Brush.linearGradient(
                    listOf(base, shine, base),
                    start = Offset(x - w / 2, 0f),
                    end = Offset(x + w / 2, size.height),
                ),
            )
        }
    }
}

/** Platzhalter für eine große Videokarte (Startseite, Suche). */
@Composable
fun VideoCardPlaceholder(modifier: Modifier = Modifier) {
    val inGrid = LocalCardInGrid.current
    Column(modifier.fillMaxWidth()) {
        Spacer(
            Modifier
                .fillMaxWidth()
                .aspectRatio(16f / 9f)
                .shimmer(RoundedCornerShape(if (inGrid) 12.dp else 0.dp)),
        )
        Row(Modifier.padding(start = 12.dp, end = 12.dp, top = 12.dp, bottom = 20.dp)) {
            Spacer(
                Modifier
                    .size(36.dp)
                    .shimmer(CircleShape),
            )
            Spacer(Modifier.width(12.dp))
            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Spacer(
                    Modifier
                        .fillMaxWidth(0.92f)
                        .height(14.dp)
                        .shimmer(),
                )
                Spacer(
                    Modifier
                        .fillMaxWidth(0.55f)
                        .height(12.dp)
                        .shimmer(),
                )
            }
        }
    }
}

/** Platzhalter für eine kompakte Zeile (Vorschaubild links). */
@Composable
fun VideoRowPlaceholder(modifier: Modifier = Modifier) {
    Row(
        modifier
            .fillMaxWidth()
            .padding(horizontal = 12.dp, vertical = 6.dp),
    ) {
        Spacer(
            Modifier
                .width(160.dp)
                .aspectRatio(16f / 9f)
                .shimmer(RoundedCornerShape(8.dp)),
        )
        Spacer(Modifier.width(12.dp))
        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Spacer(
                Modifier
                    .fillMaxWidth()
                    .height(14.dp)
                    .shimmer(),
            )
            Spacer(
                Modifier
                    .fillMaxWidth(0.6f)
                    .height(12.dp)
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

/** Platzhalter für eine Short-Kachel (hochkant). */
@Composable
fun ShortCardPlaceholder(modifier: Modifier = Modifier) {
    Spacer(
        modifier
            .aspectRatio(9f / 16f)
            .shimmer(RoundedCornerShape(10.dp)),
    )
}

// ---------------------------------------------------------------- Raster mit mehreren Spalten

/** True, wenn eine Karte in einem Raster mit mehreren Spalten steht – dann mit runden Ecken und Abstand. */
val LocalCardInGrid = compositionLocalOf { false }

/** Mindestbreite einer Videokarte: darüber kommen weitere Spalten dazu (Tablet, Querformat, Foldable). */
val VideoCardMinWidth: Dp = 340.dp

/**
 * Liste aus Videokarten, die auf breiten Bildschirmen zum Raster wird – wie youtube.com:
 * auf dem Handy eine Spalte (unverändert), ab doppelter Kartenbreite zwei und mehr.
 */
@Composable
fun AdaptiveVideoGrid(
    state: LazyGridState,
    modifier: Modifier = Modifier,
    contentPadding: PaddingValues = PaddingValues(0.dp),
    minWidth: Dp = VideoCardMinWidth,
    content: LazyGridScope.(columns: Int) -> Unit,
) {
    BoxWithConstraints(modifier) {
        val columns = (maxWidth / minWidth).toInt().coerceAtLeast(1)
        val multi = columns > 1
        CompositionLocalProvider(LocalCardInGrid provides multi) {
            LazyVerticalGrid(
                columns = GridCells.Fixed(columns),
                state = state,
                contentPadding = if (multi) contentPadding.plusHorizontal(12.dp) else contentPadding,
                horizontalArrangement = Arrangement.spacedBy(if (multi) 12.dp else 0.dp),
            ) { content(columns) }
        }
    }
}

private fun PaddingValues.plusHorizontal(extra: Dp): PaddingValues = PaddingValues(
    start = calculateLeftPadding(androidx.compose.ui.unit.LayoutDirection.Ltr) + extra,
    top = calculateTopPadding(),
    end = calculateRightPadding(androidx.compose.ui.unit.LayoutDirection.Ltr) + extra,
    bottom = calculateBottomPadding(),
)

/** Eintrag über die ganze Breite des Rasters (Überschriften, Regale, Ladeanzeige). */
fun LazyGridScope.fullWidthItem(key: Any? = null, content: @Composable LazyGridItemScope.() -> Unit) =
    item(key = key, span = { GridItemSpan(maxLineSpan) }, content = content)

/** Platzhalter-Karten für den ersten Ladevorgang – so viele, wie in etwa auf den Bildschirm passen. */
fun LazyGridScope.videoCardPlaceholders(count: Int = 6) =
    items(count, key = { "placeholder-$it" }, contentType = { "placeholder" }) { VideoCardPlaceholder() }
