package de.abilas.gxtube.player

import androidx.media3.common.C
import androidx.media3.common.ForwardingSimpleBasePlayer
import androidx.media3.common.Player
import androidx.media3.common.util.UnstableApi
import com.google.common.util.concurrent.Futures
import com.google.common.util.concurrent.ListenableFuture

/**
 * Der Player, wie ihn Benachrichtigung, Sperrbildschirm und Kopfhörer sehen. ExoPlayer selbst kennt immer nur das
 * eine laufende Video – „Zurück“ sprang dort deshalb nur an den Anfang und „Weiter“ fehlte ganz. Hier gehen beide an
 * den [PlayerController], der Warteschlange, Vorschläge und die vorher gesehenen Videos kennt.
 *
 * Außerdem bleibt die Benachrichtigung stehen, während das nächste Video lädt: ExoPlayer ist dann kurz leer, und ohne
 * Benachrichtigung dürfte Android die Wiedergabe im Hintergrund anhalten.
 */
@UnstableApi
class SessionPlayer(private val local: Player) : ForwardingSimpleBasePlayer(local) {

    /** Es hat sich etwas geändert, das ExoPlayer nicht meldet (anderes Video, neue Vorschläge). */
    fun refresh() = invalidateState()

    override fun getState(): State {
        val state = super.getState()
        val n = PlayerController.now.value ?: return state
        val builder = state.buildUpon().setAvailableCommands(
            skipCommands(state.availableCommands, canSkipNext = PlayerController.canSkipNext),
        )
        if (!local.currentTimeline.isEmpty) return builder.build()
        return builder
            .setPlayerError(null)
            .setIsLoading(false)
            .setPlaylist(
                listOf(
                    MediaItemData.Builder(n.video.id)
                        .setMediaItem(PlayerController.mediaItem(n.video))
                        .setIsPlaceholder(true)
                        .build(),
                ),
            )
            .setCurrentMediaItemIndex(0)
            .setContentPositionMs(0)
            .setContentBufferedPositionMs(PositionSupplier.ZERO)
            .setTotalBufferedDurationMs(PositionSupplier.ZERO)
            .setCurrentAd(C.INDEX_UNSET, C.INDEX_UNSET)
            .setPlaybackState(if (n.loading) STATE_BUFFERING else STATE_IDLE)
            .build()
    }

    override fun handleSeek(mediaItemIndex: Int, positionMs: Long, seekCommand: Int): ListenableFuture<*> {
        when (seekCommand) {
            COMMAND_SEEK_TO_NEXT, COMMAND_SEEK_TO_NEXT_MEDIA_ITEM -> PlayerController.next()
            COMMAND_SEEK_TO_PREVIOUS, COMMAND_SEEK_TO_PREVIOUS_MEDIA_ITEM -> PlayerController.previous()
            else -> return super.handleSeek(mediaItemIndex, positionMs, seekCommand)
        }
        return Futures.immediateVoidFuture()
    }

    /** Abspielen nach einem Fehler: neu laden – der alte Stand des Players hilft dann nicht weiter. */
    override fun handlePrepare(): ListenableFuture<*> {
        val n = PlayerController.now.value
        when {
            n?.error != null -> PlayerController.retry()
            // Lädt gerade: ExoPlayer hat noch nichts, das er vorbereiten könnte
            local.currentTimeline.isEmpty -> Unit
            else -> return super.handlePrepare()
        }
        return Futures.immediateVoidFuture()
    }

    /** Der Player gehört der App und läuft weiter, auch wenn der Dienst endet. */
    override fun handleRelease(): ListenableFuture<*> = Futures.immediateVoidFuture()

    companion object {
        /** „Zurück“ gibt es immer (notfalls an den Anfang), „Weiter“ nur, wenn danach etwas kommt. */
        internal fun skipCommands(available: Player.Commands, canSkipNext: Boolean): Player.Commands =
            available.buildUpon()
                .addAll(Player.COMMAND_SEEK_TO_PREVIOUS, Player.COMMAND_SEEK_TO_PREVIOUS_MEDIA_ITEM)
                .removeAll(Player.COMMAND_SEEK_TO_NEXT, Player.COMMAND_SEEK_TO_NEXT_MEDIA_ITEM)
                .addIf(Player.COMMAND_SEEK_TO_NEXT, canSkipNext)
                .addIf(Player.COMMAND_SEEK_TO_NEXT_MEDIA_ITEM, canSkipNext)
                .build()
    }
}
