package pk.techtonic.touchlock

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent

/**
 * Agent control: lock/unlock the touch from shell (Shizuku) or any app.
 *   am broadcast -a pk.techtonic.touchlock.LOCK
 *   am broadcast -a pk.techtonic.touchlock.UNLOCK
 * (Custom actions — exempt from the Android 8 implicit-broadcast ban.
 * The app must not be force-stopped for the broadcast to arrive.)
 */
class GrabReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        ShizukuRunner.init(context)
        when (intent.action) {
            ACTION_LOCK -> {
                val prefs = Prefs(context)
                if (prefs.lockActive) return
                Thread {
                    val secs = prefs.timerSeconds
                    TouchLockController.lock(context.applicationContext, secs)
                }.start()
            }
            ACTION_UNLOCK -> {
                // v1.2.0 user order: unlock only by timer or power
                // Power + Volume Down chord. Broadcast unlock is disabled.
                return
            }
        }
    }

    companion object {
        const val ACTION_LOCK = "pk.techtonic.touchlock.LOCK"
        const val ACTION_UNLOCK = "pk.techtonic.touchlock.UNLOCK"
    }
}
