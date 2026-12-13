package pk.techtonic.touchlock

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.media.AudioManager
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import androidx.core.app.NotificationCompat

/**
 * Foreground service that watches the unlock triggers while a lock is
 * engaged and enforces the auto-release timer.
 *
 * Unlock triggers:
 *  (a) double-press power: SCREEN_OFF followed by SCREEN_ON within 1.5s
 *      (only while locked — a single press or a slow re-wake does nothing);
 *  (b) volume key press (backup): VOLUME_CHANGED_ACTION while locked;
 *  (c) broadcast pk.techtonic.touchlock.UNLOCK (agent / shell);
 *  (d) timer: the helper itself releases at the timeout; this service
 *      also unlocks at the same deadline as a second safety net.
 *
 * Known conflict: if the phone's "quickly open camera" gesture is ON,
 * a double-press of power ALSO opens the camera. The lock still releases
 * (that is the point), the camera simply opens on top. MainActivity shows
 * the gesture state so the user can switch the primary unlock to volume.
 */
class TouchLockService : Service() {

    private val handler = Handler(Looper.getMainLooper())
    private var lastScreenOffAt: Long = 0L
    private var timerRunnable: Runnable? = null
    private var notifRunnable: Runnable? = null

    private val screenReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            val prefs = Prefs(context)
            if (!prefs.lockActive) return
            when (intent.action) {
                Intent.ACTION_SCREEN_OFF -> {
                    lastScreenOffAt = System.currentTimeMillis()
                }
                Intent.ACTION_SCREEN_ON -> {
                    val offAt = lastScreenOffAt
                    lastScreenOffAt = 0L
                    if (offAt > 0 && System.currentTimeMillis() - offAt <= DOUBLE_PRESS_WINDOW_MS) {
                        unlockInBackground("power double-press")
                    }
                }
            }
        }
    }

    private val volumeReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            val prefs = Prefs(context)
            if (!prefs.lockActive || !prefs.volumeUnlock) return
            if (VOLUME_CHANGED_ACTION == intent.action) {
                // NOTE: the "android.media.EXTRA_*" value keys are literals —
                // AudioManager has no public EXTRA_VOLUME_STREAM_VALUE /
                // EXTRA_PREV_VOLUME_STREAM_VALUE constants in the SDK stub.
                val prev = intent.getIntExtra("android.media.EXTRA_PREV_VOLUME_STREAM_VALUE", -1)
                val cur = intent.getIntExtra("android.media.EXTRA_VOLUME_STREAM_VALUE", -1)
                if (prev != -1 && cur != -1 && prev != cur) {
                    unlockInBackground("volume key")
                }
            }
        }
    }

    override fun onCreate() {
        super.onCreate()
        createChannel()
        startForeground(NOTIF_ID, buildNotification("Touch Lock — dekh raha hai"))
        val screenFilter = IntentFilter().apply {
            addAction(Intent.ACTION_SCREEN_OFF)
            addAction(Intent.ACTION_SCREEN_ON)
        }
        registerReceiver(screenReceiver, screenFilter)
        val volFilter = IntentFilter(VOLUME_CHANGED_ACTION)
        registerReceiver(volumeReceiver, volFilter)
        scheduleAutoRelease()
        startNotificationCountdown()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        startForeground(NOTIF_ID, buildNotification(countdownText()))
        scheduleAutoRelease()
        startNotificationCountdown()
        return START_STICKY
    }

    override fun onDestroy() {
        cancelAutoRelease()
        notifRunnable?.let { handler.removeCallbacks(it) }
        notifRunnable = null
        try { unregisterReceiver(screenReceiver) } catch (e: IllegalArgumentException) { /* ignore */ }
        try { unregisterReceiver(volumeReceiver) } catch (e: IllegalArgumentException) { /* ignore */ }
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    private fun scheduleAutoRelease() {
        cancelAutoRelease()
        val prefs = Prefs(this)
        val releaseAt = prefs.lockReleaseAt
        if (!prefs.lockActive || releaseAt <= 0L) return
        val delay = releaseAt - System.currentTimeMillis()
        if (delay <= 0L) {
            unlockInBackground("timer")
            return
        }
        // Capture in a local val: a mutable property cannot be smart-cast
        // to non-null for postDelayed (Kotlin: "Smart cast impossible").
        val runnable = Runnable { unlockInBackground("timer (auto-release)") }
        timerRunnable = runnable
        handler.postDelayed(runnable, delay)
    }

    private fun cancelAutoRelease() {
        timerRunnable?.let { handler.removeCallbacks(it) }
        timerRunnable = null
    }

    private fun unlockInBackground(reason: String) {
        Thread {
            val result = TouchLockController.unlock(this, reason)
            val prefs = Prefs(this)
            prefs.lastStatusText = result.message
            // Refresh the notification one last time, then stop.
            try {
                val nm = getSystemService(NotificationManager::class.java)
                nm.notify(NOTIF_ID, buildNotification(result.message))
            } catch (e: Exception) {
                // ignore
            }
            stopSelf()
        }.start()
    }

    private fun createChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val channel = NotificationChannel(
                CHANNEL_ID,
                "Touch Lock",
                NotificationManager.IMPORTANCE_LOW
            )
            val manager = getSystemService(NotificationManager::class.java)
            manager.createNotificationChannel(channel)
        }
    }

    /** v1.2.0: hide mode mein bhi notification par baqi waqt nazar aata rahe. */
    private fun countdownText(): String {
        val prefs = Prefs(this)
        if (!prefs.lockActive || prefs.lockReleaseAt <= 0L) return "Touch Lock — dekh raha hai"
        val remain = ((prefs.lockReleaseAt - System.currentTimeMillis()) / 1000L).coerceAtLeast(0L)
        val mins = remain / 60L
        val secs = remain % 60L
        return "Touch LOCKED hai — auto-unlock: " + mins + " min " + secs + " sec baqi"
    }

    private fun startNotificationCountdown() {
        notifRunnable?.let { handler.removeCallbacks(it) }
        val runnable = object : Runnable {
            override fun run() {
                val prefs = Prefs(this@TouchLockService)
                if (!prefs.lockActive) return
                try {
                    val nm = getSystemService(NotificationManager::class.java)
                    nm.notify(NOTIF_ID, buildNotification(countdownText()))
                } catch (e: Exception) {
                    // ignore
                }
                handler.postDelayed(this, 5000L)
            }
        }
        notifRunnable = runnable
        handler.postDelayed(runnable, 5000L)
    }

    private fun buildNotification(text: String): Notification {
        val openIntent = Intent(this, MainActivity::class.java)
        val pending = PendingIntent.getActivity(
            this, 0, openIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(android.R.drawable.ic_lock_idle_lock)
            .setContentTitle("Agent Touch Lock")
            .setContentText(text)
            .setContentIntent(pending)
            .setOngoing(true)
            .build()
    }

    companion object {
        const val CHANNEL_ID = "touchlock_guard"
        const val NOTIF_ID = 2001
        const val DOUBLE_PRESS_WINDOW_MS = 1500L
        /** "android.media.VOLUME_CHANGED_ACTION" (literal — the AudioManager
         *  constant is VOLUME_CHANGED_ACTION, not ACTION_VOLUME_CHANGED). */
        const val VOLUME_CHANGED_ACTION = "android.media.VOLUME_CHANGED_ACTION"

        fun start(context: Context) {
            val intent = Intent(context, TouchLockService::class.java)
            try {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                    context.startForegroundService(intent)
                } else {
                    context.startService(intent)
                }
            } catch (e: Exception) {
                // Background start of a foreground service can be refused on
                // API 31+ (e.g. from the LOCK broadcast). The lock itself
                // still works — the helper enforces its own timeout. The
                // power/volume unlock triggers simply stay off until the
                // app is opened again.
            }
        }
    }
}
