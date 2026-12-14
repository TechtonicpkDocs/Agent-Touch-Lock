package pk.techtonic.touchlock

import android.content.Context

class Prefs(context: Context) {
    private val appContext = context.applicationContext
    private val sp = context.getSharedPreferences(LocaleHelper.PREFS_NAME, Context.MODE_PRIVATE)

    /** v1.3.0: selected UI language ("en" default on fresh install, or "ur"). */
    var language: String
        get() = LocaleHelper.language(appContext)
        set(v) = sp.edit().putString(LocaleHelper.KEY_LANGUAGE, v).apply()

    /**
     * Language in which [lastStatusText] / [lastTestText] were written.
     * When it differs from [language] (language switch, or an update from
     * a pre-v1.3.0 build), MainActivity replaces the stored texts with a
     * fresh localized status so no stale-language text is ever shown.
     */
    var statusLanguage: String
        get() = sp.getString("status_language", "") ?: ""
        set(v) = sp.edit().putString("status_language", v).apply()

    /** Auto-release timer in seconds: presets 15s-120min + manual 1-180 min, default 60, max 10800 (180 min; v1.4.0 user order: cartoon movies run longer than 45 minutes). */
    var timerSeconds: Int
        get() {
            val stored = sp.getInt("timer_seconds", -1)
            if (stored > 0) return stored.coerceIn(15, 10800)
            // Migrate old minutes pref (fresh installs showed 1 min = 60s).
            return (sp.getInt("timer_minutes", 1) * 60).coerceIn(15, 10800)
        }
        set(v) = sp.edit().putInt("timer_seconds", v.coerceIn(15, 10800)).apply()

    /** v1.4.0 delayed lock: grace minutes before touch disables itself (1/2/5/10, default 1). */
    var delayMinutes: Int
        get() = sp.getInt("delay_minutes", 1).let { if (it in listOf(1, 2, 5, 10)) it else 1 }
        set(v) = sp.edit().putInt("delay_minutes", if (v in listOf(1, 2, 5, 10)) v else 1).apply()

    /** Epoch millis when a pending delayed lock engages (0 = none pending). */
    var delayLockAt: Long
        get() = sp.getLong("delay_lock_at", 0L)
        set(v) = sp.edit().putLong("delay_lock_at", v).apply()

    /** Lock duration in seconds captured when the delayed lock was set. */
    var delayLockSeconds: Int
        get() = sp.getInt("delay_lock_seconds", 0)
        set(v) = sp.edit().putInt("delay_lock_seconds", v).apply()

    /** Kept for compatibility; derived from timerSeconds. */
    var timerMinutes: Int
        get() = (timerSeconds + 59) / 60
        set(v) { timerSeconds = v * 60 }

    /** Vibrate on lock/unlock (default ON). */
    var vibrate: Boolean
        get() = sp.getBoolean("vibrate", true)
        set(v) = sp.edit().putBoolean("vibrate", v).apply()

    /** Volume-key unlock backup (default ON). */
    var volumeUnlock: Boolean
        get() = false // v1.2.0 user order: volume unlock disabled
        set(v) = sp.edit().putBoolean("volume_unlock", v).apply()

    /** Last detected touchscreen node, cached after a successful detect. */
    var touchNode: String?
        get() = sp.getString("touch_node", null)
        set(v) = sp.edit().putString("touch_node", v).apply()

    /** Last status line shown on the main screen. */
    var lastStatusText: String
        get() = sp.getString("last_status", null)
            ?: LocaleHelper.localized(appContext).getString(R.string.status_unlocked)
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

    /** v1.2.0: screen_off_timeout value from before the lock (-1 = none saved). For restore after a crash. */
    var savedScreenTimeout: Long
        get() = sp.getLong("saved_screen_timeout", -1L)
        set(v) = sp.edit().putLong("saved_screen_timeout", v).apply()

    /** v1.2.2: app to bring forward after Lock and Hide ("" = Auto, find the video app). */
    var hideTargetPackage: String
        get() = sp.getString("hide_target_package", "") ?: ""
        set(v) = sp.edit().putString("hide_target_package", v).apply()

    /** Epoch millis when the auto-release fires (0 = no timer). */
    var lockReleaseAt: Long
        get() = sp.getLong("lock_release_at", 0L)
        set(v) = sp.edit().putLong("lock_release_at", v).apply()
}
