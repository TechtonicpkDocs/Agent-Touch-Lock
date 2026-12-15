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
import android.os.PowerManager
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
 *  (a) v1.5.0 user order: Power + Volume Down chord, both keys together
 *      (second down while first held, within 600ms), read as real key
 *      events via shell `getevent -lt` (kirizuku). Triple-press power is
 *      REMOVED: each press toggled screen on/off/on so it never
 *      registered reliably (cartoon incident 2026-12-15). Android may
 *      also take a screenshot on this chord; cannot be blocked without
 *      accessibility, stated honestly in UI.
 *  (b) timer auto-release. Volume-only/manual unlock stays disabled.
 * Delayed-lock grace cancel: same Power + Volume Down chord.
 */
class TouchLockService : Service() {

    private val handler = Handler(Looper.getMainLooper())
    @Volatile private var keyWatcherProcess: Process? = null
    @Volatile private var keyWatcherRunning = false
    private var timerRunnable: Runnable? = null
    private var delayRunnable: Runnable? = null
    @Volatile private var delayEngaging = false
    private var delayAttempts = 0
    private var notifRunnable: Runnable? = null
    private var wakeLock: PowerManager.WakeLock? = null

    private val screenReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            val prefs = Prefs(context)
            if (!prefs.lockActive && prefs.delayLockAt <= 0L) return
            when (intent.action) {
                Intent.ACTION_SCREEN_OFF, Intent.ACTION_SCREEN_ON -> {
                    if (prefs.lockActive) watchdogCheck()
                }
                Intent.ACTION_USER_PRESENT -> {
                    // Even if the pattern is opened, touch stays off
                    // until the set time.
                    if (prefs.lockActive) watchdogCheck()
                }
            }
        }
    }

    /** v1.5.0: watch real key events via shell getevent; chord = both DOWN overlapping. */
    private fun startKeyWatcher() {
        if (keyWatcherRunning) return
        keyWatcherRunning = true
        Thread {
            var powerDownAt = 0L; var volDownAt = 0L
            var powerHeld = false; var volHeld = false; var chordFired = false
            try {
                val proc = ShizukuRunner.startShellStream("getevent -lt") ?: return@Thread
                keyWatcherProcess = proc
                val reader = proc.inputStream.bufferedReader()
                while (keyWatcherRunning) {
                    val l = reader.readLine() ?: break
                    val isPower = l.contains("KEY_POWER")
                    val isVol = l.contains("KEY_VOLUMEDOWN")
                    if (!isPower && !isVol) continue
                    val down = l.trimEnd().endsWith("DOWN")
                    val up = l.trimEnd().endsWith("UP")
                    val now = System.currentTimeMillis()
                    if (isPower && down) { powerHeld = true; powerDownAt = now }
                    if (isPower && up) { powerHeld = false; chordFired = false }
                    if (isVol && down) { volHeld = true; volDownAt = now }
                    if (isVol && up) { volHeld = false; chordFired = false }
                    if (powerHeld && volHeld && !chordFired &&
                        kotlin.math.abs(powerDownAt - volDownAt) <= CHORD_WINDOW_MS) {
                        chordFired = true
                        onChord(this)
                    }
                }
            } catch (e: Exception) {
                // restarted by 5-second countdown tick
            } finally {
                keyWatcherRunning = false
                keyWatcherProcess = null
            }
        }.start()
    }

    private fun stopKeyWatcher() {
        keyWatcherRunning = false
        try { keyWatcherProcess?.destroy() } catch (e: Exception) { /* ignore */ }
        keyWatcherProcess = null
    }

    private fun onChord(context: Context) {
        val prefs = Prefs(context)
        if (prefs.lockActive) {
            unlockInBackground(LocaleHelper.localized(context).getString(R.string.reason_power), wakeAfter = true)
        } else if (prefs.delayLockAt > 0L) {
            handler.post { cancelDelayedLock() }
        }
    }

    override fun attachBaseContext(newBase: Context) {
        super.attachBaseContext(LocaleHelper.wrap(newBase))
    }

    override fun onCreate() {
        super.onCreate()
        ShizukuRunner.init(this)
        createChannel()
        startForeground(
            NOTIF_ID,
            buildNotification(LocaleHelper.localized(this).getString(R.string.notif_watching))
        )
        val screenFilter = IntentFilter().apply {
            addAction(Intent.ACTION_SCREEN_OFF)
            addAction(Intent.ACTION_SCREEN_ON)
            addAction(Intent.ACTION_USER_PRESENT)
        }
        registerReceiver(screenReceiver, screenFilter)
        startKeyWatcher()
        scheduleAutoRelease()
        scheduleDelayedLock()
        startNotificationCountdown()
        keepScreenAwake()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        startForeground(NOTIF_ID, buildNotification(countdownText()))
        startKeyWatcher()
        scheduleAutoRelease()
        scheduleDelayedLock()
        startNotificationCountdown()
        keepScreenAwake()
        return START_STICKY
    }

    override fun onDestroy() {
        stopKeyWatcher()
        releaseScreenAwake()
        cancelAutoRelease()
        delayRunnable?.let { handler.removeCallbacks(it) }
        delayRunnable = null
        notifRunnable?.let { handler.removeCallbacks(it) }
        notifRunnable = null
        try { unregisterReceiver(screenReceiver) } catch (e: IllegalArgumentException) { /* ignore */ }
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
            unlockInBackground(LocaleHelper.localized(this).getString(R.string.reason_timer))
            return
        }
        // Capture in a local val: a mutable property cannot be smart-cast
        // to non-null for postDelayed (Kotlin: "Smart cast impossible").
        val runnable = Runnable {
            unlockInBackground(LocaleHelper.localized(this).getString(R.string.reason_timer_auto))
        }
        timerRunnable = runnable
        handler.postDelayed(runnable, delay)
    }

    private fun cancelAutoRelease() {
        timerRunnable?.let { handler.removeCallbacks(it) }
        timerRunnable = null
    }

    /** v1.4.0: engage the pending delayed lock when its grace time ends. */
    private fun scheduleDelayedLock() {
        delayRunnable?.let { handler.removeCallbacks(it) }
        delayRunnable = null
        val prefs = Prefs(this)
        if (prefs.lockActive || prefs.delayLockAt <= 0L) return
        val delay = prefs.delayLockAt - System.currentTimeMillis()
        if (delay <= 0L) {
            engageDelayedLock()
            return
        }
        val runnable = Runnable { engageDelayedLock() }
        delayRunnable = runnable
        handler.postDelayed(runnable, delay)
    }

    private fun engageDelayedLock() {
        if (delayEngaging) return
        val prefs = Prefs(this)
        if (prefs.lockActive || prefs.delayLockAt <= 0L) return
        delayEngaging = true
        Thread {
            try {
                val secs = if (prefs.delayLockSeconds > 0) prefs.delayLockSeconds else prefs.timerSeconds
                val result = TouchLockController.lock(this, secs)
                val ctx = LocaleHelper.localized(this)
                if (result.ok) {
                    delayAttempts = 0
                    prefs.lastStatusText = ctx.getString(R.string.status_delay_engaged)
                    scheduleAutoRelease()
                    keepScreenAwake()
                    notifyNow(countdownText())
                } else {
                    // Screen off or pattern showing: retry for up to about
                    // five minutes, then give up honestly (never fake).
                    delayAttempts++
                    if (delayAttempts >= 10) {
                        delayAttempts = 0
                        prefs.delayLockAt = 0L
                        prefs.delayLockSeconds = 0
                        prefs.lastStatusText = ctx.getString(R.string.status_delay_failed, result.message)
                        notifyNow(prefs.lastStatusText)
                        stopSelf()
                    } else {
                        prefs.lastStatusText = ctx.getString(R.string.status_delay_retry, result.message)
                        notifyNow(prefs.lastStatusText)
                        val retry = Runnable { engageDelayedLock() }
                        delayRunnable = retry
                        handler.postDelayed(retry, 30_000L)
                    }
                }
            } finally {
                delayEngaging = false
            }
        }.start()
    }

    /** Power + Volume Down chord during the grace time cancels the pending delayed lock. */
    private fun cancelDelayedLock() {
        delayRunnable?.let { handler.removeCallbacks(it) }
        delayRunnable = null
        delayAttempts = 0
        val prefs = Prefs(this)
        prefs.delayLockAt = 0L
        prefs.delayLockSeconds = 0
        val ctx = LocaleHelper.localized(this)
        prefs.lastStatusText = ctx.getString(R.string.status_delay_cancelled)
        TouchLockController.vibrate(this)
        notifyNow(prefs.lastStatusText)
        if (!prefs.lockActive) stopSelf()
    }

    private fun notifyNow(text: String) {
        try {
            val nm = getSystemService(NotificationManager::class.java)
            nm.notify(NOTIF_ID, buildNotification(text))
        } catch (e: Exception) {
            // ignore
        }
    }

    /**
     * v1.2.2 watchdog: if the lock is active and time remains but the
     * grab process has died, re-grab immediately — pattern screen, home
     * screen, any screen: physical touch stays off. Touch returns only
     * by timer or Power + Volume Down chord.
     */
    @Volatile private var watchdogRunning = false
    private fun watchdogCheck() {
        if (watchdogRunning) return
        val prefs = Prefs(this)
        if (!prefs.lockActive) return
        if (prefs.lockReleaseAt - System.currentTimeMillis() <= 3000L) return
        watchdogRunning = true
        Thread {
            try {
                val p2 = Prefs(this)
                val pid = p2.lockPid
                val alive = pid > 0 && TouchLockController.isProcessAlive(pid)
                val status = TouchLockController.readStatusFile()
                val grabbed = status != null && status.startsWith("GRABBED")
                if (p2.lockActive && (!alive || !grabbed)) {
                    TouchLockController.relockForWatchdog(this)
                }
            } catch (e: Exception) {
                // retried at the next 5-second check
            } finally {
                watchdogRunning = false
            }
        }.start()
    }

    private fun unlockInBackground(reason: String, wakeAfter: Boolean = false) {
        Thread {
            val result = TouchLockController.unlock(this, reason)
            if (wakeAfter) wakeScreen()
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

    /** After a chord unlock the screen may be off; wake it. */
    private fun wakeScreen() {
        try {
            val pm = getSystemService(POWER_SERVICE) as PowerManager
            @Suppress("DEPRECATION")
            val wl = pm.newWakeLock(
                PowerManager.SCREEN_BRIGHT_WAKE_LOCK or PowerManager.ACQUIRE_CAUSES_WAKEUP,
                "touchlock:wake"
            )
            wl.setReferenceCounted(false)
            wl.acquire(3_000L)
        } catch (e: Exception) { /* ignore */ }
    }

    private fun createChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val channel = NotificationChannel(
                CHANNEL_ID,
                LocaleHelper.localized(this).getString(R.string.notif_channel_name),
                NotificationManager.IMPORTANCE_LOW
            )
            val manager = getSystemService(NotificationManager::class.java)
            manager.createNotificationChannel(channel)
        }
    }

    /** v1.2.0: remaining time stays visible in the notification, also in hide mode. */
    private fun countdownText(): String {
        val ctx = LocaleHelper.localized(this)
        val prefs = Prefs(this)
        if (!prefs.lockActive && prefs.delayLockAt > 0L) {
            val remainDelay = ((prefs.delayLockAt - System.currentTimeMillis()) / 1000L).coerceAtLeast(0L)
            return ctx.getString(
                R.string.notif_delay_countdown,
                LocaleHelper.num(ctx, remainDelay / 60L),
                LocaleHelper.num(ctx, remainDelay % 60L)
            )
        }
        if (!prefs.lockActive || prefs.lockReleaseAt <= 0L) {
            return ctx.getString(R.string.notif_watching)
        }
        val remain = ((prefs.lockReleaseAt - System.currentTimeMillis()) / 1000L).coerceAtLeast(0L)
        val mins = remain / 60L
        val secs = remain % 60L
        return ctx.getString(
            R.string.notif_countdown,
            LocaleHelper.num(ctx, mins),
            LocaleHelper.num(ctx, secs)
        )
    }

    private fun startNotificationCountdown() {
        notifRunnable?.let { handler.removeCallbacks(it) }
        val runnable = object : Runnable {
            override fun run() {
                val prefs = Prefs(this@TouchLockService)
                if (!prefs.lockActive && prefs.delayLockAt <= 0L) return
                try {
                    val nm = getSystemService(NotificationManager::class.java)
                    nm.notify(NOTIF_ID, buildNotification(countdownText()))
                } catch (e: Exception) {
                    // ignore
                }
                watchdogCheck()
                if (!keyWatcherRunning) startKeyWatcher()
                handler.postDelayed(this, 5000L)
            }
        }
        notifRunnable = runnable
        handler.postDelayed(runnable, 5000L)
    }

    /**
     * v1.2.0 user order: the pattern must not appear during the lock.
     * The pattern is NOT disabled or bypassed — the screen is kept awake
     * so it never turns off and triggers the pattern: wakelock plus, via
     * shell, screen_off_timeout raised beyond the lock duration, with
     * the old value saved. If the screen is turned off with the power
     * button, Android may ask for the pattern — that is OS security and
     * the app does not block it.
     */
    private fun keepScreenAwake() {
        val prefs = Prefs(this)
        if (!prefs.lockActive) return
        val remainMs = (prefs.lockReleaseAt - System.currentTimeMillis()).coerceAtLeast(60_000L)
        try {
            if (wakeLock?.isHeld != true) {
                val pm = getSystemService(POWER_SERVICE) as PowerManager
                @Suppress("DEPRECATION")
                val wl = pm.newWakeLock(
                    PowerManager.SCREEN_BRIGHT_WAKE_LOCK or PowerManager.ON_AFTER_RELEASE,
                    "touchlock:screen"
                )
                wl.setReferenceCounted(false)
                wl.acquire(remainMs + 120_000L)
                wakeLock = wl
            }
        } catch (e: Exception) { /* ignore */ }
        Thread {
            try {
                if (prefs.savedScreenTimeout < 0L) {
                    val cur = ShizukuRunner.runShell("settings get system screen_off_timeout")
                        .stdout.trim().toLongOrNull()
                    if (cur != null && cur > 0L) prefs.savedScreenTimeout = cur
                }
                val needed = remainMs + 120_000L
                ShizukuRunner.runShell("settings put system screen_off_timeout " + needed)
            } catch (e: Exception) { /* ignore */ }
        }.start()
    }

    /** On unlock/destroy, release the wakelock and restore the old screen timeout. */
    private fun releaseScreenAwake() {
        try {
            if (wakeLock?.isHeld == true) wakeLock?.release()
        } catch (e: Exception) { /* ignore */ }
        wakeLock = null
        val prefs = Prefs(this)
        val saved = prefs.savedScreenTimeout
        if (saved > 0L) {
            prefs.savedScreenTimeout = -1L
            Thread {
                try {
                    ShizukuRunner.runShell("settings put system screen_off_timeout " + saved)
                } catch (e: Exception) { /* ignore */ }
            }.start()
        }
    }

    private fun buildNotification(text: String): Notification {
        val openIntent = Intent(this, MainActivity::class.java)
        val pending = PendingIntent.getActivity(
            this, 0, openIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        // v1.4.0 user order: no unlock guide in the notification panel,
        // and the notification content stays hidden on the lock screen.
        // The grab itself is untouched by the notification — touch stays
        // disabled until the timer ends or a real Power + Volume Down chord unlock,
        // and the 5-second watchdog re-engages it if it ever drops.
        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(android.R.drawable.ic_lock_idle_lock)
            .setContentTitle(LocaleHelper.localized(this).getString(R.string.app_name))
            .setContentText(text)
            .setContentIntent(pending)
            .setOngoing(true)
            .setVisibility(NotificationCompat.VISIBILITY_SECRET)
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .build()
    }

    companion object {
        const val CHANNEL_ID = "touchlock_guard"
        const val NOTIF_ID = 2001
        const val CHORD_WINDOW_MS = 600L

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
