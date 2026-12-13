package pk.techtonic.touchlock

import android.Manifest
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
 * Agent Touch Lock v1.1.0 FINAL — GPT dev prompt + Gemini UI prompt (navy/teal, big status circle). Grab mechanism unchanged from proven v1.0.3.
 *
 * v1.0.3 fix: helper opens the touchscreen node O_RDONLY, not O_RDWR.
 * Shell (uid 2000, via Shizuku) may only READ input devices (SELinux),
 * so the O_RDWR open failed with Permission denied on the phone in
 * v1.0.2. EVIOCGRAB works on a read-only fd. The helper already runs
 * via Shizuku (TouchLockController.lock -> ShizukuRunner.runShell) —
 * it never ran as the app user; the open mode was the only defect.
 *
 * v1.0.1 fix: ShizukuProvider + API_V23 permission (pehle manifest mein
 * nahi thay, is liye binder kabhi nahi aata tha aur app "BAND hai"
 * dikhati thi). Ab app sirf Shizuku ko dekhti hai — server aur ijazat
 * hi kaafi hain.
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
                    Toast.makeText(this, "Shizuku ki ijazat mil gayi", Toast.LENGTH_SHORT).show()
                    detectNodeInBackground()
                } else {
                    Toast.makeText(this, "Shizuku ki ijazat nahi mili", Toast.LENGTH_LONG).show()
                }
            }
        }

    /** Binder milte hi status refresh + node detect (sticky: pehle se mila hua binder bhi foran fire karta hai). */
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

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)
        prefs = Prefs(this)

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

        testCounterText.setOnClickListener {
            if (testRunning) {
                testHits++
                testCounterText.text = "Test taps: " + testHits
            }
        }

        val shizukuButton: Button = findViewById(R.id.shizuku_button)
        shizukuButton.setOnClickListener { ensureShizuku() }

        val timerGroup: RadioGroup = findViewById(R.id.timer_group)
        val timerGroup2: RadioGroup = findViewById(R.id.timer_group2)
        val timerGroup3: RadioGroup = findViewById(R.id.timer_group3)
        var syncingTimer = false
        fun showTimer(secs: Int) {
            syncingTimer = true
            timerGroup.clearCheck(); timerGroup2.clearCheck(); timerGroup3.clearCheck()
            when (secs) {
                15 -> timerGroup.check(R.id.timer_15)
                30 -> timerGroup.check(R.id.timer_30)
                120 -> timerGroup2.check(R.id.timer_120)
                300 -> timerGroup2.check(R.id.timer_300)
                600 -> timerGroup2.check(R.id.timer_600)
                900 -> timerGroup3.check(R.id.timer_900)
                1800 -> timerGroup3.check(R.id.timer_1800)
                2700 -> timerGroup3.check(R.id.timer_2700)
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
                else -> 60
            }
            prefs.timerSeconds = secs
            showTimer(secs)
        }
        timerGroup.setOnCheckedChangeListener(timerListener)
        timerGroup2.setOnCheckedChangeListener(timerListener)
        timerGroup3.setOnCheckedChangeListener(timerListener)
        val manualInput: android.widget.EditText = findViewById(R.id.manual_minutes)
        val manualStatus: TextView = findViewById(R.id.manual_status)
        findViewById<Button>(R.id.manual_set_button).setOnClickListener {
            val mins = manualInput.text.toString().trim().toIntOrNull()
            if (mins == null || mins < 1 || mins > 45) {
                manualStatus.text = "Ghalat number: 1 se 45 minute ke darmiyan likhein. / Enter 1 to 45 minutes."
            } else {
                prefs.timerSeconds = mins * 60
                showTimer(mins * 60)
                manualStatus.text = "Timer set: " + mins + " min (" + (mins * 60) + " sec). LOCK dabane par yahi chalega."
                log(manualStatus.text.toString())
            }
        }

        val vibrateSwitch: Switch = findViewById(R.id.vibrate_switch)
        vibrateSwitch.isChecked = prefs.vibrate
        vibrateSwitch.setOnCheckedChangeListener { _, checked -> prefs.vibrate = checked }

        // v1.2.2: user khud chun sakta hai LOCK AND HIDE ke baad konsi app
        // samne aye (Playit cartoon wala asal use case). Auto = video wali app.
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
            log("LOCK AND HIDE target: " + if (prefs.hideTargetPackage.isEmpty()) "Auto (video wali app)" else prefs.hideTargetPackage)
        }
        targetGroup.setOnCheckedChangeListener(targetListener)
        targetGroup2.setOnCheckedChangeListener(targetListener)

        val lockButton: Button = findViewById(R.id.lock_button)
        lockButton.setOnClickListener { doLock(hideAfterLock = false) }

        val lockHideButton: Button = findViewById(R.id.lock_hide_button)
        lockHideButton.setOnClickListener { doLock(hideAfterLock = true) }

        val unlockButton: Button = findViewById(R.id.unlock_button)
        unlockButton.setOnClickListener { doUnlock("button") }

        val testButton: Button = findViewById(R.id.test_button)
        testButton.setOnClickListener { doTest60() }

        Shizuku.addRequestPermissionResultListener(shizukuPermissionListener)
        Shizuku.addBinderReceivedListenerSticky(shizukuBinderListener)
        Shizuku.addBinderDeadListener(shizukuBinderDeadListener)
        askNotificationPermission()
        checkCameraGesture()
        nodeText.text = "Touchscreen node: " + (prefs.touchNode ?: "abhi detect nahi hua")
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

    private fun askNotificationPermission() {
        if (Build.VERSION.SDK_INT >= 33) {
            if (checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) {
                requestPermissions(arrayOf(Manifest.permission.POST_NOTIFICATIONS), REQ_NOTIF)
            }
        }
    }

    /** If the app was killed while locked, check whether the grab is still alive. */
    private fun recoverLockState() {
        if (!prefs.lockActive) return
        Thread {
            val status = TouchLockController.readStatusFile()
            val alive = prefs.lockPid > 0 && TouchLockController.isProcessAlive(prefs.lockPid)
            runOnUiThread {
                if (status != null && status.startsWith("GRABBED") && alive) {
                    log("Lock abhi bhi engaged hai (PID " + prefs.lockPid + "). Unlock dabayein ya timer ka intezar karein.")
                    TouchLockService.start(this)
                } else {
                    prefs.lockActive = false
                    prefs.lockPid = 0L
                    prefs.lastStatusText = "Pehla lock khatam ho chuka tha (app band ho gayi thi). Ab unlocked hai."
                    statusText.text = prefs.lastStatusText
                    log("Purana lock ab nahi hai — state saaf kar di.")
                }
            }
        }.start()
    }

    /** v1.2.0 crash safety: lock nahi hai lekin purani screen timeout save hai to wapas lagao. */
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
        log("Screen timeout purani value par wapas laga di (" + saved + " ms).")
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
            AlertDialog.Builder(this)
                .setTitle("Shizuku nahi chal raha")
                .setMessage("Pehle kirizuku app khol kar Start karein, phir dobara koshish karein.")
                .setPositiveButton("Theek hai", null)
                .show()
            return
        }
        if (!ShizukuRunner.hasPermission()) {
            ShizukuRunner.requestPermission(REQ_SHIZUKU)
        } else {
            Toast.makeText(this, "Shizuku tayyar hai", Toast.LENGTH_SHORT).show()
            detectNodeInBackground()
        }
    }

    /** Touchscreen node dikhayein — Shizuku tayyar hote hi (background thread; UI thread par shell nahi chalta). */
    private fun detectNodeInBackground() {
        if (nodeDetectRunning) return
        if (!prefs.touchNode.isNullOrBlank()) {
            nodeText.text = "Touchscreen node: " + prefs.touchNode
            return
        }
        nodeDetectRunning = true
        nodeText.text = "Touchscreen node: detect ho raha hai..."
        Thread {
            val (detected, _) = TouchLockController.detectTouchNode()
            runOnUiThread {
                nodeDetectRunning = false
                if (detected != null) {
                    prefs.touchNode = detected
                    nodeText.text = "Touchscreen node: " + detected
                } else {
                    nodeText.text = "Touchscreen node: abhi detect nahi hua"
                }
            }
        }.start()
    }

    private fun refreshStatus() {
        val alive = ShizukuRunner.isBinderAlive()
        val granted = ShizukuRunner.hasPermission()
        shizukuText.text = when {
            !alive -> "[X] Shizuku: BAND hai — pehle Shizuku Start karein"
            !granted -> "[!] Shizuku: chal raha hai — ijazat dein"
            else -> "[OK] Shizuku: TAYYAR hai"
        }
        bannerText.visibility = if (alive && granted) android.view.View.GONE else android.view.View.VISIBLE
        if (prefs.lockActive) {
            circleText.setBackgroundResource(R.drawable.circle_locked)
            circleText.text = "LOCKED"
            val remain = ((prefs.lockReleaseAt - System.currentTimeMillis()) / 1000L).coerceAtLeast(0L)
            countdownText.text = if (prefs.lockReleaseAt > 0) "Auto-unlock: " + remain + " sec baqi" else ""
        } else {
            circleText.setBackgroundResource(if (alive && granted) R.drawable.circle_ready else R.drawable.circle_error)
            circleText.text = if (alive && granted) "READY" else "SETUP"
            countdownText.text = ""
        }
    }

    private fun checkCameraGesture() {
        val value = try {
            Settings.Secure.getString(contentResolver, "camera_gesture_disabled")
        } catch (e: Exception) {
            null
        }
        cameraText.text = when (value) {
            "1" -> "Camera shortcut: OFF hai — double-press power safe hai (camera nahi khulay ga)."
            "0" -> "Camera shortcut: ON hai — double-press power se camera bhi khul sakta hai. Unlock ke liye volume key istemal karein."
            else -> "Camera shortcut: pata nahi chal saka — double-press power se camera khul sakta hai."
        }
    }

    private fun doLock(hideAfterLock: Boolean) {
        if (testRunning) {
            Toast.makeText(this, "Test chal raha hai — pehle usay khatam honay dein", Toast.LENGTH_LONG).show()
            return
        }
        // v1.2.0 Lock and Hide: agar lock pehle se laga hai to dobara grab
        // nahi karna — sirf screen peeche bhej do, lock aur timer waisa hi.
        if (hideAfterLock && prefs.lockActive) {
            log("Lock pehle se laga hai — pehle wali app maloom kar ke screen hide kar raha hoon.")
            Thread {
                val previous = detectPreviousAppPackage()
                runOnUiThread { hideToPreviousApp(previous) }
            }.start()
            return
        }
        val secs = prefs.timerSeconds
        log("Lock kar raha hoon (" + secs + " sec timer)...")
        Thread {
            // v1.2.1 fix: lock lagne se PEHLE previous app maloom karo.
            // Sirf moveTaskToBack par bharosa karne se task stack mein
            // peeche wali app (maslan WhatsApp) samne aa jati thi, video
            // wali app nahi. Ab pehle woh app save hoti hai, GRABBED
            // confirm honay ke baad usi ko samne laya jata hai.
            val previous = if (hideAfterLock) detectPreviousAppPackage() else null
            if (hideAfterLock) {
                runOnUiThread {
                    log(
                        if (previous != null) "Wapas lane wali app: " + previous
                        else "Previous app maloom nahi ho saki — moveTaskToBack fallback chalega."
                    )
                }
            }
            val result = TouchLockController.lock(this, secs)
            runOnUiThread {
                log(result.message)
                statusText.text = prefs.lastStatusText
                nodeText.text = "Touchscreen node: " + (prefs.touchNode ?: "—")
                if (!result.ok) {
                    // Lock confirm nahi hua — hide bilkul nahi karna.
                    AlertDialog.Builder(this)
                        .setTitle("Lock nahi hua")
                        .setMessage(result.message)
                        .setPositiveButton("Theek hai", null)
                        .show()
                } else if (hideAfterLock) {
                    // GRABBED confirm honay ke BAAD hi hide: pehle wali app
                    // (maslan YouTube) samne aati hai, touch band rehta hai,
                    // foreground service + notification + auto-release chalte
                    // rehte hain. finish() istemal nahi hota.
                    log("Lock confirm ho gaya — screen hide kar raha hoon, pehle wali app samne aaye gi.")
                    hideToPreviousApp(previous)
                }
            }
        }.start()
    }

    /**
     * v1.2.1: lock se pehle woh app maloom karo jis par wapas jana hai.
     * Tarjeeh: (1) jis app mein media chal raha hai (video wali app,
     * maslan YouTube — yahi asal maqsad hai), (2) recents mein touchlock
     * ke baad sab se recent task, (3) resumed activities ki tartib.
     * Apni app, launcher aur system UI previous app nahi samjhe jate.
     * Background thread par chalana hai (shell call hai).
     */
    private fun detectPreviousAppPackage(): String? {
        // v1.2.2: user ne app chuni hai to andaza khatam, wahi samne aye gi.
        val chosen = prefs.hideTargetPackage
        if (chosen.isNotBlank()) {
            runOnUiThread { log("Target app user ki chuni hui hai: " + chosen) }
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
        } catch (e: Exception) { /* launcher maloom na ho to bhi aage barho */ }

        fun valid(pkg: String?): Boolean =
            !pkg.isNullOrBlank() && pkg.contains('.') && !skip.contains(pkg)

        try {
            // 1) Chalti hui media wali app (state=3 matlab playing).
            val media = ShizukuRunner.runShell("dumpsys media_session")
            var currentPkg: String? = null
            // v1.2.2 BUG FIX: dumpsys media_session mein "package=" hota hai,
            // "pkg=" nahi. v1.2.1 ka regex kabhi match nahi hua, is liye
            // video wali app mili hi nahi aur recents se WhatsApp aa gaya.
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
        } catch (e: Exception) { /* recents par gir jao */ }

        try {
            // 2) Recents: sab se recent task pehle aata hai.
            val recents = ShizukuRunner.runShell("dumpsys activity recents")
            val affinity = Regex("""\bA=([a-zA-Z0-9_.]+)""")
            val component = Regex("""cmp=([a-zA-Z0-9_.]+)/""")
            for (line in recents.stdout.lineSequence()) {
                if (!line.contains("Recent #")) continue
                val pkg = affinity.find(line)?.groups?.get(1)?.value
                    ?: component.find(line)?.groups?.get(1)?.value
                if (valid(pkg)) return pkg
            }
        } catch (e: Exception) { /* activities par gir jao */ }

        try {
            // 3) Resumed activities ki tartib.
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
     * v1.2.1: GRABBED confirm honay ke baad previous app ko shell se
     * samne lao (monkey launcher intent maujooda task ko front par lata
     * hai), phir apni task peeche karo. Previous app maloom na ho to
     * purana moveTaskToBack fallback hai aur wajah log mein likhi jati
     * hai. Hide fail ho jaye to bhi lock, service aur auto-release
     * mehfooz rehte hain.
     */
    private fun hideToPreviousApp(previous: String?) {
        if (previous == null) {
            log("Previous app maloom nahi — moveTaskToBack fallback istemal ho raha hai.")
            moveOwnTaskToBack()
            return
        }
        Thread {
            // v1.2.2: previous app samne lao, intezar karo, foreground
            // verify karo, na aye to dobara koshish. moveTaskToBack sirf
            // tab jab apni app abhi bhi samne ho, warna woh peeche wali
            // (WhatsApp) ko samne la sakta hai — yahi v1.2.1 ki race thi.
            var foreground: String? = null
            for (attempt in 1..3) {
                try {
                    ShizukuRunner.runShell(
                        "monkey -p " + previous + " -c android.intent.category.LAUNCHER 1"
                    )
                } catch (e: Exception) { /* verify par gir jao */ }
                try { Thread.sleep(1200L) } catch (e: Exception) { }
                foreground = currentForegroundPackage()
                if (foreground == previous) break
                val fg = foreground
                runOnUiThread {
                    log("Koshish " + attempt + ": samne " + (fg ?: "maloom nahi") + " hai, " + previous + " nahi — dobara.")
                }
            }
            val fgFinal = foreground
            runOnUiThread {
                if (fgFinal == previous) {
                    log("Previous app samne aa gayi aur verify ho gayi: " + previous)
                } else {
                    log("Previous app (" + previous + ") samne verify nahi hui, samne hai: " + (fgFinal ?: "maloom nahi"))
                    if (fgFinal == packageName) moveOwnTaskToBack()
                }
            }
        }.start()
    }

    /** Shell se abhi samne wali (resumed) app ka package. Background thread. */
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
            log("Screen hide nahi ho saki — lock phir bhi laga hai, timer par khud khul jaye ga.")
            Toast.makeText(
                this,
                "Lock lag gaya hai lekin screen hide nahi hui. Timer par touch khud khul jaye ga.",
                Toast.LENGTH_LONG
            ).show()
        }
    }

    private fun doUnlock(reason: String) {
        // v1.2.0 user order: touch sirf timer ya power double press se
        // wapas chale ga. Manual unlock button lock ke doran kaam nahi kare ga.
        if (prefs.lockActive) {
            Toast.makeText(this, "Unlock sirf timer khatam honay par ya power button double press se hoga.", Toast.LENGTH_LONG).show()
            log("Manual unlock roka gaya — sirf timer ya double power.")
            return
        }
        Thread {
            val result = TouchLockController.unlock(this, reason)
            runOnUiThread {
                log(result.message)
                statusText.text = prefs.lastStatusText
                if (!result.ok) {
                    AlertDialog.Builder(this)
                        .setTitle("Unlock nahi hua")
                        .setMessage(result.message)
                        .setPositiveButton("Theek hai", null)
                        .show()
                }
            }
        }.start()
    }

    private fun doTest60() {
        if (testRunning) {
            Toast.makeText(this, "Test pehle se chal raha hai", Toast.LENGTH_SHORT).show()
            return
        }
        if (!ShizukuRunner.isReady()) {
            ensureShizuku()
            return
        }
        testHits = 0
        testAttempts = 0
        testCounterText.text = "Test taps: 0"
        testStatusText.text = "Test shuru ho raha hai (60 sec)..."
        log("Test Grab 60s shuru...")
        Thread {
            val result = TouchLockController.lock(this, 60)
            runOnUiThread {
                if (!result.ok) {
                    log("Test lock nahi hua: " + result.message)
                    testStatusText.text = "Test nahi chala: " + result.message
                    AlertDialog.Builder(this)
                        .setTitle("Test lock nahi hua")
                        .setMessage(result.message)
                        .setPositiveButton("Theek hai", null)
                        .show()
                    return@runOnUiThread
                }
                testRunning = true
                testStatusText.text = "TEST CHAL RAHA HAI — screen ko haath se chhoo kar dekhein, kuch nahi hona chahiye. Counter khud barhega (agent ke tap se)."
                log("Test lock ho gaya (" + result.node + "). Ab har 10 sec mein agent ka tap aaye ga.")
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
                    finishTest("60 sec pooray ho gaye")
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
            val unlock = TouchLockController.unlock(this, "test khatam (" + how + ")")
            runOnUiThread {
                val summary = "TEST KHATAM (" + how + ").\n" +
                    "Agent ke taps: " + testAttempts + ", counter: " + testHits + ".\n" +
                    "Agar counter barha to agent ka tap kaam karta hai (grab sirf bahar ka touch rokta hai).\n" +
                    "Agar aap ne haath se chhooa aur counter nahi barha to grab kaam karta hai.\n" +
                    "Agar counter nahi barha to injected tap bhi ruk gaya — mechanism is phone par kaam nahi karta.\n" +
                    unlock.message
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
