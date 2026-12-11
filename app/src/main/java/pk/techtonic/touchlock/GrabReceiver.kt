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
        when (intent.action) {
            ACTION_LOCK -> {
                val prefs = Prefs(context)
                if (prefs.lockActive) return
                Thread {
                    val secs = prefs.timerMinutes * 60
                    TouchLockController.lock(context.applicationContext, secs)
                }.start()
            }
            ACTION_UNLOCK -> {
                Thread {
                    TouchLockController.unlock(context.applicationContext, "agent broadcast")
                }.start()
            }
        }
    }

    companion object {
        const val ACTION_LOCK = "pk.techtonic.touchlock.LOCK"
        const val ACTION_UNLOCK = "pk.techtonic.touchlock.UNLOCK"
    }
}
