package app.remotetv.android.tile

import android.service.quicksettings.Tile
import android.service.quicksettings.TileService
import app.remotetv.android.RemoteTvApp
import app.remotetv.shared.LinkState
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch

/**
 * Quick Settings tiles (v4 7.3: a control for pause and mute that works without opening the app).
 * They use the same process-wide brain as the activity.
 */
abstract class RemoteTileService : TileService() {
    private var watch: Job? = null
    protected val holder get() = (application as RemoteTvApp).holder

    abstract val key: String
    abstract fun stateFor(muted: Boolean?): Int

    override fun onStartListening() {
        super.onStartListening()
        holder.startInBackground()
        watch?.cancel()
        watch = holder.scope.launch(Dispatchers.Main) {
            holder.brain.state.collect { s ->
                val tile = qsTile ?: return@collect
                tile.state = if (s.tv != LinkState.CONNECTED) Tile.STATE_UNAVAILABLE else stateFor(s.muted)
                tile.subtitle = when (s.tv) {
                    LinkState.CONNECTED -> null
                    LinkState.NEEDS_PAIRING -> "Pair in app"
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
        holder.scope.launch {
            holder.ensureStarted()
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
