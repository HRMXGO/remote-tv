package app.remotetv.android

import android.app.Application
import app.remotetv.android.brain.BrainHolder

/** Process-wide owner of the brain, so the activity and the Quick Settings tiles share one. */
class RemoteTvApp : Application() {
    lateinit var holder: BrainHolder
        private set

    override fun onCreate() {
        super.onCreate()
        holder = BrainHolder(this)
    }
}
