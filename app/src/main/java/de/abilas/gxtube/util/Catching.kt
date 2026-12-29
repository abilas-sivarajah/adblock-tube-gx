package de.abilas.gxtube.util

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.TimeoutCancellationException

/**
 * Wie [runCatching], aber ein Abbruch (Seite verlassen, neue Anfrage) bleibt ein Abbruch – sonst erscheint er als
 * Fehlermeldung ("… was cancelled") oder die Folgeschritte laufen noch, obwohl niemand mehr da ist.
 */
internal inline fun <R> catching(block: () -> R): Result<R> =
    runCatching(block).onFailure { if (it is CancellationException && it !is TimeoutCancellationException) throw it }
