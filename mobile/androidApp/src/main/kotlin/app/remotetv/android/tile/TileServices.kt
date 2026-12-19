package app.remotetv.android.tile

import android.service.quicksettings.Tile
import android.service.quicksettings.TileService
import app.remotetv.android.RemoteTvApp
import app.remotetv.android.ui.ButtonLogic
import app.remotetv.shared.LinkState
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch

/**
 * Quick Settings tiles (v4 7.3: a control for pause and mute that works without opening the app).
 * They use the same process-wide brain as the activity and gate clicks on an active authenticated
 * connection for the currently configured TV host (never raising a pairing prompt or sending stale clicks).
 */
abstract class RemoteTileService : TileService() {
    private var watch: Job? = null
    @Volatile private var renderedHost: String? = null
    protected val holder get() = (application as RemoteTvApp).holder

    abstract val key: String
    abstract fun stateFor(muted: Boolean?): Int

    override fun onStartListening() {
        super.onStartListening()
        holder.startSavedInBackground("tile")
        watch?.cancel()
        watch = holder.scope.launch(Dispatchers.Main) {
            holder.brain.state.collect { s ->
                val tile = qsTile ?: return@collect
                renderedHost = holder.settings.value.tvHost
                tile.state = if (s.tv != LinkState.CONNECTED) Tile.STATE_UNAVAILABLE else stateFor(s.muted)
                tile.subtitle = when (s.tv) {
                    LinkState.CONNECTED -> null
                    LinkState.CONNECTING -> "Connecting…"
                    LinkState.NEEDS_PAIRING -> "Pair in app"
                    LinkState.DENIED -> "Refused on TV"
                    else -> "TV offline"
                }
                tile.updateTile()
            }
        }
    }

    override fun onStopListening() {
        watch?.cancel()
        watch = null
        super.onStopListening()
    }

    override fun onClick() {
        super.onClick()
        val expectedHost = renderedHost ?: holder.settings.value.tvHost
        if (!ButtonLogic.canDispatchTileClick(holder.brain.state.value.tv, expectedHost, holder.settings.value.tvHost)) {
            holder.startSavedInBackground("tile_click")
            return
        }
        holder.scope.launch {
            holder.ensureStarted()
            if (!ButtonLogic.canDispatchTileClick(holder.brain.state.value.tv, expectedHost, holder.settings.value.tvHost)) {
                return@launch
            }
            holder.brain.key(key)
        }
    }
}

class PlayPauseTileService : RemoteTileService() {
    override val key = "play_pause"
    override fun stateFor(muted: Boolean?) = Tile.STATE_INACTIVE
}

class MuteTileService : RemoteTileService() {
    override val key = "mute"
    override fun stateFor(muted: Boolean?) = if (muted == true) Tile.STATE_ACTIVE else Tile.STATE_INACTIVE
}
