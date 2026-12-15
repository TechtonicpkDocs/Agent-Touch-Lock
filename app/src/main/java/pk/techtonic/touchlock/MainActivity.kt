package pk.techtonic.touchlock

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.widget.Button
import android.widget.RadioGroup
import android.widget.Switch
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import rikka.shizuku.Shizuku

/**
 * Agent Touch Lock — GPT dev prompt + Gemini UI prompt (navy/teal, big
 * status circle). Grab mechanism unchanged from proven v1.0.3.
 * v1.3.0: professional English/Urdu language system (LocaleHelper) and
 * fixed signing; the tested lock mechanism is untouched.
 *
 * v1.0.3 fix: helper opens the touchscreen node O_RDONLY, not O_RDWR.
 * Shell (uid 2000, via Shizuku) may only READ input devices (SELinux),
 * so the O_RDWR open failed with Permission denied on the phone in
 * v1.0.2. EVIOCGRAB works on a read-only fd. The helper already runs
 * via Shizuku (TouchLockController.lock -> ShizukuRunner.runShell) —
 * it never ran as the app user; the open mode was the only defect.
 *
 * v1.0.1 fix: ShizukuProvider + API_V23 permission (they were missing
 * from the manifest, so the binder never arrived and the app showed
 * Shizuku as off). The app now only checks Shizuku — server plus
 * permission is enough.
 *
 * Test Grab 60s: locks the touch for 60 seconds and auto-fires an injected
 * tap at the counter every 10 seconds. While locked, a physical tap must do
 * nothing (the counter must not move from a hand tap); the counter moves
 * only from the agent's injected taps. After 60 seconds the lock releases
 * itself and the summary tells whether the mechanism works.
 */
class MainActivity : AppCompatActivity() {

    private lateinit var prefs: Prefs
    private lateinit var statusText: TextView
    private lateinit var shizukuText: TextView
    private lateinit var nodeText: TextView
    private lateinit var cameraText: TextView
    private lateinit var testCounterText: TextView
    private lateinit var testStatusText: TextView
    private lateinit var logText: TextView
    private lateinit var bannerText: TextView
    private lateinit var circleText: TextView
    private lateinit var countdownText: TextView

    private val uiHandler = Handler(Looper.getMainLooper())
    private val logLines = ArrayDeque<String>()

    private var testRunning = false
    private var testAttempts = 0
    private var testHits = 0
    private var testTapRunnable: Runnable? = null
    private var refreshRunnable: Runnable? = null
    private var nodeDetectRunning = false

    private val shizukuPermissionListener =
        Shizuku.OnRequestPermissionResultListener { requestCode, grantResult ->
            if (requestCode == REQ_SHIZUKU) {
                refreshStatus()
                if (grantResult == PackageManager.PERMISSION_GRANTED) {
                    Toast.makeText(this, R.string.toast_shizuku_granted, Toast.LENGTH_SHORT).show()
                    detectNodeInBackground()
                } else {
                    Toast.makeText(this, R.string.toast_shizuku_denied, Toast.LENGTH_LONG).show()
                }
            }
        }

    /** On binder arrival: refresh status + detect node (sticky: an already-received binder fires at once). */
    private val shizukuBinderListener =
        Shizuku.OnBinderReceivedListener {
            runOnUiThread {
                refreshStatus()
                if (ShizukuRunner.hasPermission()) detectNodeInBackground()
            }
        }

    private val shizukuBinderDeadListener =
        Shizuku.OnBinderDeadListener {
            runOnUiThread { refreshStatus() }
        }

    override fun attachBaseContext(newBase: Context) {
        super.attachBaseContext(LocaleHelper.wrap(newBase))
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)
        prefs = Prefs(this)
        ShizukuRunner.init(this)
        syncStatusLanguage()
        setupLanguageToggle()
        if (LocaleHelper.isUrdu(this)) {
            LocaleHelper.applyNastaleeq(this, window.decorView)
        } else {
            // The Urdu chip always renders in Nastaleeq, also in English mode.
            LocaleHelper.applyNastaleeqTo(this, findViewById(R.id.lang_urdu_button))
        }

        statusText = findViewById(R.id.status_text)
        shizukuText = findViewById(R.id.shizuku_text)
        nodeText = findViewById(R.id.node_text)
        cameraText = findViewById(R.id.camera_text)
        testCounterText = findViewById(R.id.test_counter_text)
        testStatusText = findViewById(R.id.test_status_text)
        logText = findViewById(R.id.log_text)
        bannerText = findViewById(R.id.shizuku_banner)
        circleText = findViewById(R.id.status_circle)
        countdownText = findViewById(R.id.countdown_text)
        bannerText.setOnClickListener { ensureShizuku() }

        testCounterText.text = getString(R.string.test_taps, LocaleHelper.num(this, 0))
        testCounterText.setOnClickListener {
            if (testRunning) {
                testHits++
                testCounterText.text =
                    getString(R.string.test_taps, LocaleHelper.num(this, testHits))
            }
        }

        val shizukuButton: Button = findViewById(R.id.shizuku_button)
        shizukuButton.setOnClickListener { ensureShizuku() }

        val timerGroup: RadioGroup = findViewById(R.id.timer_group)
        val timerGroup2: RadioGroup = findViewById(R.id.timer_group2)
        val timerGroup3: RadioGroup = findViewById(R.id.timer_group3)
        val timerGroup4: RadioGroup = findViewById(R.id.timer_group4)
        var syncingTimer = false
        fun showTimer(secs: Int) {
            syncingTimer = true
            timerGroup.clearCheck(); timerGroup2.clearCheck(); timerGroup3.clearCheck(); timerGroup4.clearCheck()
            when (secs) {
                15 -> timerGroup.check(R.id.timer_15)
                30 -> timerGroup.check(R.id.timer_30)
                120 -> timerGroup2.check(R.id.timer_120)
                300 -> timerGroup2.check(R.id.timer_300)
                600 -> timerGroup2.check(R.id.timer_600)
                900 -> timerGroup3.check(R.id.timer_900)
                1800 -> timerGroup3.check(R.id.timer_1800)
                2700 -> timerGroup3.check(R.id.timer_2700)
                3600 -> timerGroup4.check(R.id.timer_3600)
                5400 -> timerGroup4.check(R.id.timer_5400)
                7200 -> timerGroup4.check(R.id.timer_7200)
                60 -> timerGroup.check(R.id.timer_60)
                else -> { /* manual value: no preset selected */ }
            }
            syncingTimer = false
        }
        showTimer(prefs.timerSeconds)
        val timerListener = RadioGroup.OnCheckedChangeListener { _, checkedId ->
            if (syncingTimer || checkedId == -1) return@OnCheckedChangeListener
            val secs = when (checkedId) {
                R.id.timer_15 -> 15
                R.id.timer_30 -> 30
                R.id.timer_120 -> 120
                R.id.timer_300 -> 300
                R.id.timer_600 -> 600
                R.id.timer_900 -> 900
                R.id.timer_1800 -> 1800
                R.id.timer_2700 -> 2700
                R.id.timer_3600 -> 3600
                R.id.timer_5400 -> 5400
                R.id.timer_7200 -> 7200
                else -> 60
            }
            prefs.timerSeconds = secs
            showTimer(secs)
        }
        timerGroup.setOnCheckedChangeListener(timerListener)
        timerGroup2.setOnCheckedChangeListener(timerListener)
        timerGroup3.setOnCheckedChangeListener(timerListener)
        timerGroup4.setOnCheckedChangeListener(timerListener)
        val manualInput: android.widget.EditText = findViewById(R.id.manual_minutes)
        val manualStatus: TextView = findViewById(R.id.manual_status)
        findViewById<Button>(R.id.manual_set_button).setOnClickListener {
            val mins = manualInput.text.toString().trim().toIntOrNull()
            if (mins == null || mins < 1 || mins > 180) {
                manualStatus.text = getString(R.string.manual_error)
            } else {
                prefs.timerSeconds = mins * 60
                showTimer(mins * 60)
                manualStatus.text = getString(
                    R.string.manual_set_status,
                    LocaleHelper.num(this, mins),
                    LocaleHelper.num(this, mins * 60)
                )
                log(manualStatus.text.toString())
            }
        }

        val vibrateSwitch: Switch = findViewById(R.id.vibrate_switch)
        vibrateSwitch.isChecked = prefs.vibrate
        vibrateSwitch.setOnCheckedChangeListener { _, checked -> prefs.vibrate = checked }

        // v1.2.2: the user chooses which app comes forward after Lock
        // and Hide (the Playit cartoon use case). Auto = the video app.
        val targetGroup: RadioGroup = findViewById(R.id.target_group)
        val targetGroup2: RadioGroup = findViewById(R.id.target_group2)
        var syncingTarget = false
        fun showTarget(pkg: String) {
            syncingTarget = true
            targetGroup.clearCheck(); targetGroup2.clearCheck()
            when (pkg) {
                "com.playit.videoplayer" -> targetGroup.check(R.id.target_playit)
                "com.google.android.youtube" -> targetGroup.check(R.id.target_youtube)
                "com.facebook.katana" -> targetGroup2.check(R.id.target_facebook)
                "com.whatsapp" -> targetGroup2.check(R.id.target_whatsapp)
                else -> targetGroup.check(R.id.target_auto)
            }
            syncingTarget = false
        }
        showTarget(prefs.hideTargetPackage)
        val targetListener = RadioGroup.OnCheckedChangeListener { _, checkedId ->
            if (syncingTarget || checkedId == -1) return@OnCheckedChangeListener
            prefs.hideTargetPackage = when (checkedId) {
                R.id.target_playit -> "com.playit.videoplayer"
                R.id.target_youtube -> "com.google.android.youtube"
                R.id.target_facebook -> "com.facebook.katana"
                R.id.target_whatsapp -> "com.whatsapp"
                else -> ""
            }
            showTarget(prefs.hideTargetPackage)
            log(
                getString(
                    R.string.log_target,
                    if (prefs.hideTargetPackage.isEmpty()) getString(R.string.target_auto)
                    else prefs.hideTargetPackage
                )
            )
        }
        targetGroup.setOnCheckedChangeListener(targetListener)
        targetGroup2.setOnCheckedChangeListener(targetListener)

        // v1.4.0 delayed lock: grace time selector (1/2/5/10 minutes).
        val delayGroup: RadioGroup = findViewById(R.id.delay_group)
        when (prefs.delayMinutes) {
            2 -> delayGroup.check(R.id.delay_2)
            5 -> delayGroup.check(R.id.delay_5)
            10 -> delayGroup.check(R.id.delay_10)
            else -> delayGroup.check(R.id.delay_1)
        }
        delayGroup.setOnCheckedChangeListener { _, checkedId ->
            prefs.delayMinutes = when (checkedId) {
                R.id.delay_2 -> 2
                R.id.delay_5 -> 5
                R.id.delay_10 -> 10
                else -> 1
            }
        }
        val delayLockButton: Button = findViewById(R.id.delay_lock_button)
        delayLockButton.setOnClickListener { doDelayedLock() }

        val lockButton: Button = findViewById(R.id.lock_button)
        lockButton.setOnClickListener { doLock(hideAfterLock = false) }

        val lockHideButton: Button = findViewById(R.id.lock_hide_button)
        lockHideButton.setOnClickListener { doLock(hideAfterLock = true) }

        val unlockButton: Button = findViewById(R.id.unlock_button)
        unlockButton.setOnClickListener { doUnlock(getString(R.string.reason_button)) }

        val testButton: Button = findViewById(R.id.test_button)
        testButton.setOnClickListener { doTest60() }

        Shizuku.addRequestPermissionResultListener(shizukuPermissionListener)
        Shizuku.addBinderReceivedListenerSticky(shizukuBinderListener)
        Shizuku.addBinderDeadListener(shizukuBinderDeadListener)
        askNotificationPermission()
        checkCameraGesture()
        nodeText.text = getString(
            R.string.node_label,
            prefs.touchNode ?: getString(R.string.node_not_detected)
        )
        statusText.text = prefs.lastStatusText
        refreshStatus()
        if (ShizukuRunner.isReady()) detectNodeInBackground()
        recoverLockState()
        restoreScreenTimeoutIfNeeded()
        startPeriodicRefresh()
    }

    override fun onDestroy() {
        Shizuku.removeRequestPermissionResultListener(shizukuPermissionListener)
        Shizuku.removeBinderReceivedListener(shizukuBinderListener)
        Shizuku.removeBinderDeadListener(shizukuBinderDeadListener)
        stopTestLoop()
        refreshRunnable?.let { uiHandler.removeCallbacks(it) }
        super.onDestroy()
    }

    override fun onResume() {
        super.onResume()
        refreshStatus()
        statusText.text = prefs.lastStatusText
    }

    /**
     * v1.3.0: if the stored status/test texts were written in another
     * language (language switch, or an update from a pre-v1.3.0 build),
     * replace them with a fresh status in the current language so no
     * stale-language text is ever shown.
     */
    private fun syncStatusLanguage() {
        if (prefs.statusLanguage == prefs.language) return
        prefs.lastStatusText = getString(
            if (prefs.lockActive) R.string.status_locked_generic
            else R.string.status_unlocked
        )
        prefs.lastTestText = ""
        prefs.statusLanguage = prefs.language
    }

    /** v1.3.0: top language toggle (English | Urdu), choice persisted in Prefs. */
    private fun setupLanguageToggle() {
        val englishButton: Button = findViewById(R.id.lang_english_button)
        val urduButton: Button = findViewById(R.id.lang_urdu_button)
        val urdu = LocaleHelper.isUrdu(this)
        englishButton.setBackgroundResource(
            if (urdu) R.drawable.lang_chip_unselected else R.drawable.lang_chip_selected
        )
        englishButton.setTextColor(getColor(if (urdu) R.color.text else R.color.bg))
        urduButton.setBackgroundResource(
            if (urdu) R.drawable.lang_chip_selected else R.drawable.lang_chip_unselected
        )
        urduButton.setTextColor(getColor(if (urdu) R.color.bg else R.color.text))
        englishButton.setOnClickListener { switchLanguage(LocaleHelper.LANG_EN) }
        urduButton.setOnClickListener { switchLanguage(LocaleHelper.LANG_UR) }
    }

    /**
     * Switch the UI language and recreate only this activity. The lock,
     * its timer and the foreground service are not touched, so switching
     * while a lock is active is safe: the grab helper and the service
     * keep running with the original release time, and the notification
     * picks up the new language on its next refresh. Switching during
     * the 60-second test is refused so the test loop is not disturbed.
     */
    private fun switchLanguage(lang: String) {
        if (lang == prefs.language) return
        if (testRunning) {
            Toast.makeText(this, R.string.toast_language_test_blocked, Toast.LENGTH_LONG).show()
            return
        }
        prefs.language = lang
        val newContext = LocaleHelper.localizedFor(this, lang)
        prefs.lastStatusText = newContext.getString(
            if (prefs.lockActive) R.string.status_locked_generic
            else R.string.status_unlocked
        )
        prefs.lastTestText = ""
        prefs.statusLanguage = lang
        recreate()
    }

    /** Show a dialog, applying Nastaleeq to its text in Urdu mode. */
    private fun showLocalizedDialog(builder: AlertDialog.Builder) {
        val dialog = builder.create()
        if (LocaleHelper.isUrdu(this)) {
            dialog.setOnShowListener {
                dialog.window?.decorView?.let { LocaleHelper.applyNastaleeq(this, it) }
            }
        }
        dialog.show()
    }

    private fun askNotificationPermission() {
        if (Build.VERSION.SDK_INT >= 33) {
            if (checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) {
                requestPermissions(arrayOf(Manifest.permission.POST_NOTIFICATIONS), REQ_NOTIF)
            }
        }
    }

    /** If the app was killed while locked, check whether the grab is still alive. */
    private fun recoverLockState() {
        if (!prefs.lockActive) {
            // v1.4.0: a pending delayed lock survives an app restart; the
            // service re-arms it (or engages at once if the time passed).
            if (prefs.delayLockAt > 0L) TouchLockService.start(this)
            return
        }
        Thread {
            val status = TouchLockController.readStatusFile()
            val alive = prefs.lockPid > 0 && TouchLockController.isProcessAlive(prefs.lockPid)
            runOnUiThread {
                if (status != null && status.startsWith("GRABBED") && alive) {
                    log(getString(R.string.log_lock_still_engaged, LocaleHelper.num(this, prefs.lockPid)))
                    TouchLockService.start(this)
                } else {
                    prefs.lockActive = false
                    prefs.lockPid = 0L
                    prefs.lastStatusText = getString(R.string.status_previous_lock_ended)
                    statusText.text = prefs.lastStatusText
                    log(getString(R.string.log_old_lock_cleared))
                }
            }
        }.start()
    }

    /** v1.2.0 crash safety: no lock, but an old screen timeout is saved — restore it. */
    private fun restoreScreenTimeoutIfNeeded() {
        if (prefs.lockActive) return
        val saved = prefs.savedScreenTimeout
        if (saved <= 0L) return
        prefs.savedScreenTimeout = -1L
        Thread {
            try {
                ShizukuRunner.runShell("settings put system screen_off_timeout " + saved)
            } catch (e: Exception) { /* ignore */ }
        }.start()
        log(getString(R.string.log_screen_timeout_restored, LocaleHelper.num(this, saved)))
    }

    private fun startPeriodicRefresh() {
        refreshRunnable = object : Runnable {
            override fun run() {
                refreshStatus()
                statusText.text = prefs.lastStatusText
                uiHandler.postDelayed(this, 2000L)
            }
        }
        uiHandler.postDelayed(refreshRunnable as Runnable, 2000L)
    }

    private fun ensureShizuku() {
        if (!ShizukuRunner.isBinderAlive()) {
            showLocalizedDialog(
                AlertDialog.Builder(this)
                    .setTitle(R.string.dialog_shizuku_title)
                    .setMessage(R.string.dialog_shizuku_message)
                    .setPositiveButton(R.string.ok_button, null)
            )
            return
        }
        if (!ShizukuRunner.hasPermission()) {
            ShizukuRunner.requestPermission(REQ_SHIZUKU)
        } else {
            Toast.makeText(this, R.string.toast_shizuku_ready, Toast.LENGTH_SHORT).show()
            detectNodeInBackground()
        }
    }

    /** Show the touchscreen node as soon as Shizuku is ready (background thread; no shell on the UI thread). */
    private fun detectNodeInBackground() {
        if (nodeDetectRunning) return
        if (!prefs.touchNode.isNullOrBlank()) {
            nodeText.text = getString(R.string.node_label, prefs.touchNode.orEmpty())
            return
        }
        nodeDetectRunning = true
        nodeText.text = getString(R.string.node_label, getString(R.string.node_detecting))
        Thread {
            val (detected, _) = TouchLockController.detectTouchNode(this)
            runOnUiThread {
                nodeDetectRunning = false
                if (detected != null) {
                    prefs.touchNode = detected
                    nodeText.text = getString(R.string.node_label, detected)
                } else {
                    nodeText.text = getString(
                        R.string.node_label,
                        getString(R.string.node_not_detected)
                    )
                }
            }
        }.start()
    }

    private fun refreshStatus() {
        val alive = ShizukuRunner.isBinderAlive()
        val granted = ShizukuRunner.hasPermission()
        shizukuText.text = getString(
            when {
                !alive -> R.string.shizuku_status_off
                !granted -> R.string.shizuku_status_no_permission
                else -> R.string.shizuku_status_ready
            }
        )
        bannerText.visibility = if (alive && granted) android.view.View.GONE else android.view.View.VISIBLE
        if (prefs.lockActive) {
            circleText.setBackgroundResource(R.drawable.circle_locked)
            circleText.text = getString(R.string.circle_locked)
            val remain = ((prefs.lockReleaseAt - System.currentTimeMillis()) / 1000L).coerceAtLeast(0L)
            countdownText.text = if (prefs.lockReleaseAt > 0) {
                getString(R.string.countdown, LocaleHelper.num(this, remain))
            } else {
                ""
            }
        } else {
            circleText.setBackgroundResource(if (alive && granted) R.drawable.circle_ready else R.drawable.circle_error)
            circleText.text = getString(
                if (alive && granted) R.string.circle_ready else R.string.circle_setup
            )
            countdownText.text = if (prefs.delayLockAt > 0L) {
                val remainDelay = ((prefs.delayLockAt - System.currentTimeMillis()) / 1000L).coerceAtLeast(0L)
                getString(R.string.delay_countdown, LocaleHelper.num(this, remainDelay))
            } else {
                ""
            }
        }
    }

    private fun checkCameraGesture() {
        val value = try {
            Settings.Secure.getString(contentResolver, "camera_gesture_disabled")
        } catch (e: Exception) {
            null
        }
        cameraText.text = getString(
            when (value) {
                "1" -> R.string.camera_off
                "0" -> R.string.camera_on
                else -> R.string.camera_unknown
            }
        )
    }

    private fun doLock(hideAfterLock: Boolean) {
        if (testRunning) {
            Toast.makeText(this, R.string.toast_test_running, Toast.LENGTH_LONG).show()
            return
        }
        // v1.2.0 Lock and Hide: if the lock is already engaged, do not
        // grab again — only send this screen to the background; the lock
        // and timer stay as they are.
        if (hideAfterLock && prefs.lockActive) {
            log(getString(R.string.log_lock_already_hide))
            Thread {
                val previous = detectPreviousAppPackage()
                runOnUiThread { hideToPreviousApp(previous) }
            }.start()
            return
        }
        prefs.delayLockAt = 0L
        prefs.delayLockSeconds = 0
        val secs = prefs.timerSeconds
        log(getString(R.string.log_locking, LocaleHelper.num(this, secs)))
        Thread {
            // v1.2.1 fix: determine the previous app BEFORE locking.
            // Relying only on moveTaskToBack brought the app behind in
            // the task stack (for example WhatsApp) forward, not the
            // video app. Now that app is saved first and brought forward
            // after GRABBED is confirmed.
            val previous = if (hideAfterLock) detectPreviousAppPackage() else null
            if (hideAfterLock) {
                runOnUiThread {
                    log(
                        if (previous != null) getString(R.string.log_return_app, previous)
                        else getString(R.string.log_previous_unknown_fallback)
                    )
                }
            }
            val result = TouchLockController.lock(this, secs)
            runOnUiThread {
                log(result.message)
                statusText.text = prefs.lastStatusText
                nodeText.text = getString(R.string.node_label, prefs.touchNode ?: "—")
                if (!result.ok) {
                    // Lock not confirmed — do not hide at all.
                    showLocalizedDialog(
                        AlertDialog.Builder(this)
                            .setTitle(R.string.dialog_lock_failed_title)
                            .setMessage(result.message)
                            .setPositiveButton(R.string.ok_button, null)
                    )
                } else if (hideAfterLock) {
                    // Hide only AFTER GRABBED is confirmed: the previous
                    // app (for example YouTube) comes forward, touch stays
                    // off, and the foreground service, notification and
                    // auto-release keep running. finish() is not used.
                    log(getString(R.string.log_lock_confirmed_hide))
                    hideToPreviousApp(previous)
                }
            }
        }.start()
    }

    /**
     * v1.2.1: before locking, determine the app to return to. Priority:
     * (1) the app with playing media (the video app, for example
     * YouTube — the real goal), (2) the most recent task in recents
     * after this app, (3) resumed-activity order. This app, the launcher
     * and system UI never count as the previous app. Must run on a
     * background thread (shell call).
     */
    private fun detectPreviousAppPackage(): String? {
        // v1.2.2: if the user chose an app, no guessing — that one comes forward.
        val chosen = prefs.hideTargetPackage
        if (chosen.isNotBlank()) {
            runOnUiThread { log(getString(R.string.log_target_user_chosen, chosen)) }
            return chosen
        }
        if (!ShizukuRunner.isReady()) return null
        val skip = HashSet<String>()
        skip.add(packageName)
        skip.add("android")
        skip.add("com.android.systemui")
        skip.add("moe.shizuku.privileged.api")
        try {
            val home = android.content.Intent(android.content.Intent.ACTION_MAIN)
                .addCategory(android.content.Intent.CATEGORY_HOME)
            val resolved = packageManager.resolveActivity(home, 0)
            resolved?.activityInfo?.packageName?.let { skip.add(it) }
        } catch (e: Exception) { /* continue even if the launcher is unknown */ }

        fun valid(pkg: String?): Boolean =
            !pkg.isNullOrBlank() && pkg.contains('.') && !skip.contains(pkg)

        try {
            // 1) App with playing media (state=3 means playing).
            val media = ShizukuRunner.runShell("dumpsys media_session")
            var currentPkg: String? = null
            // v1.2.2 BUG FIX: dumpsys media_session contains "package=",
            // not "pkg=". The v1.2.1 regex never matched, so the video
            // app was never found and WhatsApp came from recents.
            val token = Regex("""(?:package|pkg)=([a-zA-Z0-9_.]+)|state=PlaybackState \{state=(\d+)""")
            for (m in token.findAll(media.stdout)) {
                val pkg = m.groups[1]?.value
                val state = m.groups[2]?.value
                if (pkg != null) {
                    currentPkg = pkg
                } else if (state == "3" && valid(currentPkg)) {
                    return currentPkg
                }
            }
        } catch (e: Exception) { /* fall through to recents */ }

        try {
            // 2) Recents: the most recent task comes first.
            val recents = ShizukuRunner.runShell("dumpsys activity recents")
            val affinity = Regex("""\bA=([a-zA-Z0-9_.]+)""")
            val component = Regex("""cmp=([a-zA-Z0-9_.]+)/""")
            for (line in recents.stdout.lineSequence()) {
                if (!line.contains("Recent #")) continue
                val pkg = affinity.find(line)?.groups?.get(1)?.value
                    ?: component.find(line)?.groups?.get(1)?.value
                if (valid(pkg)) return pkg
            }
        } catch (e: Exception) { /* fall through to activities */ }

        try {
            // 3) Resumed-activity order.
            val acts = ShizukuRunner.runShell(
                "dumpsys activity activities | grep -E 'ResumedActivity|topResumedActivity'"
            )
            val resumed = Regex("""u\d+ ([a-zA-Z0-9_.]+)/""")
            for (m in resumed.findAll(acts.stdout)) {
                val pkg = m.groups[1]?.value
                if (valid(pkg)) return pkg
            }
        } catch (e: Exception) { /* fallback moveTaskToBack */ }

        return null
    }

    /**
     * v1.2.1: after GRABBED is confirmed, bring the previous app forward
     * via shell (the monkey launcher intent brings its existing task to
     * the front), then move our own task back. If the previous app is
     * unknown, the old moveTaskToBack fallback runs and the reason is
     * written to the log. Even if hiding fails, the lock, service and
     * auto-release stay safe.
     */
    private fun hideToPreviousApp(previous: String?) {
        if (previous == null) {
            log(getString(R.string.log_hide_fallback))
            moveOwnTaskToBack()
            return
        }
        Thread {
            // v1.2.2: bring the previous app forward, wait, verify the
            // foreground, retry if it did not come. moveTaskToBack only
            // when our own app is still in front; otherwise it could
            // bring the app behind (WhatsApp) forward — the v1.2.1 race.
            var foreground: String? = null
            for (attempt in 1..3) {
                try {
                    ShizukuRunner.runShell(
                        "monkey -p " + previous + " -c android.intent.category.LAUNCHER 1"
                    )
                } catch (e: Exception) { /* fall through to verify */ }
                try { Thread.sleep(1200L) } catch (e: Exception) { }
                foreground = currentForegroundPackage()
                if (foreground == previous) break
                val fg = foreground
                runOnUiThread {
                    log(
                        getString(
                            R.string.log_hide_attempt,
                            LocaleHelper.num(this, attempt),
                            fg ?: getString(R.string.foreground_unknown),
                            previous
                        )
                    )
                }
            }
            val fgFinal = foreground
            runOnUiThread {
                if (fgFinal == previous) {
                    log(getString(R.string.log_previous_verified, previous))
                } else {
                    log(
                        getString(
                            R.string.log_previous_not_verified,
                            previous,
                            fgFinal ?: getString(R.string.foreground_unknown)
                        )
                    )
                    if (fgFinal == packageName) moveOwnTaskToBack()
                }
            }
        }.start()
    }

    /** Package of the app currently in front (resumed), via shell. Background thread. */
    private fun currentForegroundPackage(): String? {
        return try {
            val acts = ShizukuRunner.runShell(
                "dumpsys activity activities | grep -E 'topResumedActivity|ResumedActivity'"
            )
            val resumed = Regex("""u\d+ ([a-zA-Z0-9_.]+)/""")
            resumed.find(acts.stdout)?.groups?.get(1)?.value
        } catch (e: Exception) {
            null
        }
    }

    private fun moveOwnTaskToBack() {
        val moved = try {
            moveTaskToBack(true)
        } catch (e: Exception) {
            false
        }
        if (!moved) {
            log(getString(R.string.log_hide_failed))
            Toast.makeText(this, R.string.toast_hide_failed, Toast.LENGTH_LONG).show()
        }
    }

    /**
     * v1.4.0 delayed lock (user order): the child asks for the phone
     * unlocked; touch keeps working for the chosen grace time
     * (1/2/5/10 minutes), then touch disables itself automatically for
     * the chosen lock duration. Cancel only by Power + Volume Down chord —
     * deliberately no in-app cancel a child could tap.
     */
    private fun doDelayedLock() {
        if (testRunning) {
            Toast.makeText(this, R.string.toast_test_running, Toast.LENGTH_LONG).show()
            return
        }
        if (prefs.lockActive) {
            Toast.makeText(this, R.string.toast_delay_already_locked, Toast.LENGTH_LONG).show()
            return
        }
        if (prefs.delayLockAt > 0L) {
            Toast.makeText(this, R.string.toast_delay_already, Toast.LENGTH_LONG).show()
            return
        }
        if (!ShizukuRunner.isReady()) {
            ensureShizuku()
            return
        }
        prefs.delayLockSeconds = prefs.timerSeconds
        prefs.delayLockAt = System.currentTimeMillis() + prefs.delayMinutes * 60_000L
        val msg = getString(
            R.string.status_delay_started,
            LocaleHelper.num(this, prefs.delayMinutes),
            LocaleHelper.num(this, (prefs.delayLockSeconds + 59) / 60)
        )
        prefs.lastStatusText = msg
        statusText.text = msg
        log(msg)
        TouchLockService.start(this)
        refreshStatus()
    }

    private fun doUnlock(reason: String) {
        // v1.2.0 user order: touch returns only by timer or power
        // Power + Volume Down chord (v1.5.0; triple-press removed). The manual unlock button does nothing while locked.
        if (prefs.lockActive) {
            Toast.makeText(this, R.string.toast_manual_unlock_blocked, Toast.LENGTH_LONG).show()
            log(getString(R.string.log_manual_unlock_blocked))
            return
        }
        Thread {
            val result = TouchLockController.unlock(this, reason)
            runOnUiThread {
                log(result.message)
                statusText.text = prefs.lastStatusText
                if (!result.ok) {
                    showLocalizedDialog(
                        AlertDialog.Builder(this)
                            .setTitle(R.string.dialog_unlock_failed_title)
                            .setMessage(result.message)
                            .setPositiveButton(R.string.ok_button, null)
                    )
                }
            }
        }.start()
    }

    private fun doTest60() {
        if (testRunning) {
            Toast.makeText(this, R.string.toast_test_already, Toast.LENGTH_SHORT).show()
            return
        }
        if (!ShizukuRunner.isReady()) {
            ensureShizuku()
            return
        }
        testHits = 0
        testAttempts = 0
        testCounterText.text = getString(R.string.test_taps, LocaleHelper.num(this, 0))
        testStatusText.text = getString(R.string.test_starting)
        log(getString(R.string.log_test_started))
        Thread {
            val result = TouchLockController.lock(this, 60)
            runOnUiThread {
                if (!result.ok) {
                    log(getString(R.string.log_test_lock_failed, result.message))
                    testStatusText.text = getString(R.string.test_not_run, result.message)
                    showLocalizedDialog(
                        AlertDialog.Builder(this)
                            .setTitle(R.string.dialog_test_lock_failed_title)
                            .setMessage(result.message)
                            .setPositiveButton(R.string.ok_button, null)
                    )
                    return@runOnUiThread
                }
                testRunning = true
                testStatusText.text = getString(R.string.test_running_status)
                log(getString(R.string.log_test_locked, result.node))
                startTestLoop()
            }
        }.start()
    }

    private fun startTestLoop() {
        stopTestLoop()
        testTapRunnable = object : Runnable {
            var count = 0
            override fun run() {
                if (!testRunning) return
                if (count >= 6) {
                    finishTest(getString(R.string.test_completed_reason))
                    return
                }
                count++
                val loc = IntArray(2)
                testCounterText.getLocationOnScreen(loc)
                val x = loc[0] + testCounterText.width / 2
                val y = loc[1] + testCounterText.height / 2
                testAttempts++
                Thread {
                    TouchLockController.injectedTap(x, y)
                }.start()
                uiHandler.postDelayed(this, 10_000L)
            }
        }
        // First injected tap after 5 seconds, then every 10 seconds.
        uiHandler.postDelayed(testTapRunnable as Runnable, 5_000L)
    }

    private fun stopTestLoop() {
        testTapRunnable?.let { uiHandler.removeCallbacks(it) }
        testTapRunnable = null
    }

    private fun finishTest(how: String) {
        if (!testRunning) return
        testRunning = false
        stopTestLoop()
        Thread {
            val unlock = TouchLockController.unlock(
                this,
                getString(R.string.reason_test, how)
            )
            runOnUiThread {
                val summary = getString(
                    R.string.test_summary,
                    how,
                    LocaleHelper.num(this, testAttempts),
                    LocaleHelper.num(this, testHits),
                    unlock.message
                )
                prefs.lastTestText = summary
                testStatusText.text = summary
                log(summary)
                statusText.text = prefs.lastStatusText
            }
        }.start()
    }

    private fun log(line: String) {
        logLines.addLast(line)
        while (logLines.size > 30) logLines.removeFirst()
        logText.text = logLines.joinToString("\n")
    }

    companion object {
        const val REQ_SHIZUKU = 100
        const val REQ_NOTIF = 101
    }
}
