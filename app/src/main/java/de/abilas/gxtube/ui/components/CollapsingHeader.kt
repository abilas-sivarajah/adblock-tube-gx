package de.abilas.gxtube.ui.components

import androidx.compose.runtime.Composable
import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.input.nestedscroll.NestedScrollConnection
import androidx.compose.ui.input.nestedscroll.NestedScrollSource
import androidx.compose.ui.layout.layout
import androidx.compose.ui.unit.Constraints
import kotlin.math.roundToInt

/** Kopfbereich, der beim Hochscrollen der Liste darunter verschwindet und beim Herunterziehen wiederkommt. */
@Stable
class CollapsingHeader {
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

/**
 * Für Seiten mit Kopf und Reitern (Kanäle): [CollapsingHeader.connection] an den Bereich mit den Listen,
 * [CollapsingHeader.modifier] an den Kopf – die Reiter darunter bleiben dann oben stehen.
 */
@Composable
fun rememberCollapsingHeader(): CollapsingHeader = remember { CollapsingHeader() }
