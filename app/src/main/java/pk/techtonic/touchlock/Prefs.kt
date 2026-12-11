package pk.techtonic.touchlock

import android.content.Context

class Prefs(context: Context) {
    private val sp = context.getSharedPreferences("touchlock", Context.MODE_PRIVATE)

    /** Auto-release timer in minutes (default 5). */
    var timerMinutes: Int
        get() = sp.getInt("timer_minutes", 5)
        set(v) = sp.edit().putInt("timer_minutes", v).apply()

    /** Volume-key unlock backup (default ON). */
    var volumeUnlock: Boolean
        get() = sp.getBoolean("volume_unlock", true)
        set(v) = sp.edit().putBoolean("volume_unlock", v).apply()

    /** Last detected touchscreen node, cached after a successful detect. */
    var touchNode: String?
        get() = sp.getString("touch_node", null)
        set(v) = sp.edit().putString("touch_node", v).apply()

    /** Last status line shown on the main screen. */
    var lastStatusText: String
        get() = sp.getString("last_status", "Abhi touch khula hai (Unlocked).") ?: "Abhi touch khula hai (Unlocked)."
        set(v) = sp.edit().putString("last_status", v).apply()

    /** Last test result line. */
    var lastTestText: String
        get() = sp.getString("last_test", "") ?: ""
        set(v) = sp.edit().putString("last_test", v).apply()

    /** Current lock state (persisted so a fresh launch can offer Unlock). */
    var lockActive: Boolean
        get() = sp.getBoolean("lock_active", false)
        set(v) = sp.edit().putBoolean("lock_active", v).apply()

    var lockPid: Long
        get() = sp.getLong("lock_pid", 0L)
        set(v) = sp.edit().putLong("lock_pid", v).apply()

    var lockNode: String
        get() = sp.getString("lock_node", "") ?: ""
        set(v) = sp.edit().putString("lock_node", v).apply()

    /** Epoch millis when the auto-release fires (0 = no timer). */
    var lockReleaseAt: Long
        get() = sp.getLong("lock_release_at", 0L)
        set(v) = sp.edit().putLong("lock_release_at", v).apply()
}
