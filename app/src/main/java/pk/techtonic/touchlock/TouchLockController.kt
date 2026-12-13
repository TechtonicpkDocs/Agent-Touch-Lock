package pk.techtonic.touchlock

import android.app.KeyguardManager
import android.content.Context
import android.os.Build
import android.os.PowerManager

/**
 * Orchestrates the touch lock. All shell calls block — callers must run
 * these on a background thread.
 *
 * Mechanism (UNVERIFIED until the user's phone proves it — see the 60s
 * test): the touchscreen evdev node is grabbed with EVIOCGRAB by the
 * native helper (run as shell via Shizuku). A grabbed device delivers
 * physical touches only to the grabbing process, which discards them.
 * Injected taps (`input tap` via InputManager) do not come from the
 * physical device, so they should keep working.
 *
 * Safety: the helper itself enforces the timeout and releases on death
 * (the kernel releases the grab when the fd closes). The app never locks
 * while the keyguard/PIN screen is showing or the screen is off.
 */
object TouchLockController {

    const val HELPER_PATH = "/data/local/tmp/touchlock-grab"
    const val STATUS_FILE = "/data/local/tmp/touchlock-status.txt"
    const val LOG_FILE = "/data/local/tmp/touchlock-log.txt"

    private val TOUCH_NAME_KEYWORDS = listOf(
        "touch", "fts", "goodix", "synaptics", "atmel", "elan", "novatek",
        "focaltech", "ilitek", "chipone", "melfas", "zinitix", "himax",
        "parade", "raydium", "sitronix", "cyttsp", "ist30xx", "mxt",
        "sec_touchscreen", "mediatek"
    )

    data class LockOutcome(val ok: Boolean, val message: String, val node: String = "", val pid: Long = 0L)
    data class SimpleOutcome(val ok: Boolean, val message: String)

    /** Pick the helper ABI the phone supports. */
    fun pickAbi(): String? {
        for (abi in Build.SUPPORTED_ABIS) {
            if (abi == "arm64-v8a" || abi == "armeabi-v7a") return abi
        }
        return null
    }

    /**
     * Find the touchscreen evdev node by parsing `getevent -p`.
     * Returns (node or null, debug info).
     */
    fun detectTouchNode(): Pair<String?, String> {
        val result = ShizukuRunner.runShell("getevent -p")
        if (result.code != 0) {
            return Pair(null, "getevent nahi chala (code " + result.code + "): " + result.stderr.trim())
        }
        val out = result.stdout
        if (out.isBlank()) return Pair(null, "getevent ne kuch nahi diya.")

        var bestPath: String? = null
        var bestScore = -1
        var deviceCount = 0
        val candidates = StringBuilder()

        var curPath: String? = null
        var curName = ""
        var curSection = ""
        val curCodes = mutableSetOf<String>()

        fun finishDevice() {
            val path = curPath ?: return
            deviceCount++
            if (curCodes.contains("0035")) {
                var score = 2
                if (curCodes.contains("0039")) score += 5
                val lower = curName.lowercase()
                if (TOUCH_NAME_KEYWORDS.any { lower.contains(it) }) score += 10
                candidates.append(path).append(" (").append(curName).append(", score ").append(score).append(")\n")
                if (score > bestScore) {
                    bestScore = score
                    bestPath = path
                }
            }
        }

        val deviceRe = Regex("""add device \d+: (/dev/input/event\d+)""")
        val codeRe = Regex("""^\s*([0-9a-f]{4})\s*:""")
        val sectionRe = Regex("""^\s*(ABS|KEY|REL|SW|MSC|LED|SND|REP|FF) \(\d+\):""")
        for (raw in out.lines()) {
            val line = raw
            val dm = deviceRe.find(line)
            if (dm != null) {
                finishDevice()
                curPath = dm.groupValues[1]
                curName = ""
                curSection = ""
                curCodes.clear()
                continue
            }
            if (curPath == null) continue
            if (line.contains("name:")) {
                val q1 = line.indexOf('"')
                val q2 = line.lastIndexOf('"')
                if (q1 >= 0 && q2 > q1) curName = line.substring(q1 + 1, q2)
                continue
            }
            val sm = sectionRe.find(line)
            if (sm != null) {
                curSection = sm.groupValues[1]
                continue
            }
            if (curSection == "ABS") {
                val cm = codeRe.find(line)
                if (cm != null) curCodes.add(cm.groupValues[1])
            }
        }
        finishDevice()

        if (bestPath == null) {
            return Pair(null, "Touchscreen node nahi mila. Devices: " + deviceCount + ".\n" + candidates.toString())
        }
        return Pair(bestPath, "Devices: " + deviceCount + ". Candidates:\n" + candidates.toString())
    }

    /**
     * Copy the native helper from the app assets into /data/local/tmp via
     * Shizuku (streams the bytes into `cat` stdin — no `unzip` needed on
     * the phone) and verify it runs. Returns (ok, message).
     *
     * v1.0.2: the helper asset is copied with `assets.open()` (InputStream)
     * ONLY. `assets.openFd()` MUST NOT be used here: aapt stores the
     * extension-less helper binary compressed (deflated) in the APK, and
     * openFd() throws FileNotFoundException on compressed assets
     * ("This file can not be opened as a file descriptor; it is probably
     * compressed") — that is exactly the v1.0.1 on-phone failure. The
     * expected size is counted from the stream itself, and build.gradle
     * additionally sets aapt noCompress for the helper as defence in depth.
     */
    fun ensureHelper(context: Context): SimpleOutcome {
        val abi = pickAbi() ?: return SimpleOutcome(false, "Is phone ka ABI (CPU) support nahi hai: " + Build.SUPPORTED_ABIS.joinToString(","))
        val assetPath = "touchlock-grab/" + abi + "/touchlock-grab"
        val assetStream = try {
            context.assets.open(assetPath)
        } catch (e: Exception) {
            return SimpleOutcome(false, "Helper asset nahi khul saka (" + assetPath + "): " + (e.message ?: ""))
        }
        // Count the bytes as they stream through, so the size check below
        // compares against the real asset size without needing openFd().
        var streamedBytes = 0L
        val counting = object : java.io.FilterInputStream(assetStream) {
            override fun read(b: ByteArray, off: Int, len: Int): Int {
                val n = super.read(b, off, len)
                if (n > 0) streamedBytes += n
                return n
            }

            override fun read(): Int {
                val n = super.read()
                if (n >= 0) streamedBytes += 1
                return n
            }
        }
        val copy = ShizukuRunner.runShellWithStdin(
            "cat > " + HELPER_PATH + " && chmod 700 " + HELPER_PATH,
            counting
        )
        try { counting.close() } catch (e: Exception) { /* ignore */ }
        if (copy.code != 0) {
            return SimpleOutcome(false, "Helper copy nahi hua (code " + copy.code + "): " + copy.stderr.trim())
        }
        if (streamedBytes <= 0) {
            return SimpleOutcome(false, "Helper asset khali hai (" + assetPath + ")")
        }
        val sizeCheck = ShizukuRunner.runShell("stat -c %s " + HELPER_PATH + " 2>/dev/null || ls -l " + HELPER_PATH)
        val sizeText = sizeCheck.stdout.trim()
        if (!sizeText.contains(streamedBytes.toString())) {
            return SimpleOutcome(false, "Helper size ghalat hai (expected " + streamedBytes + ", mila: " + sizeText + ")")
        }
        val runCheck = ShizukuRunner.runShell(HELPER_PATH)
        if (runCheck.code != 1 || !runCheck.stderr.contains("usage:")) {
            return SimpleOutcome(false, "Helper chalta nahi hai (code " + runCheck.code + "): " + runCheck.stderr.trim())
        }
        return SimpleOutcome(true, "Helper tayyar hai (" + abi + ", " + streamedBytes + " bytes)")
    }

    /** Engage the lock for [seconds] (0 = hold until released). */
    fun lock(context: Context, seconds: Int): LockOutcome {
        val km = context.getSystemService(Context.KEYGUARD_SERVICE) as KeyguardManager
        if (km.isKeyguardLocked) {
            return LockOutcome(false, "Lock screen/PIN khula hai, lock nahi hoga. Pehle phone unlock karein, phir LOCK dabayein. / Keyguard active: unlock the phone first.")
        }
        val pm = context.getSystemService(Context.POWER_SERVICE) as PowerManager
        if (!pm.isInteractive) {
            return LockOutcome(false, "Screen off hai — pehle screen on karein, phir Lock dabayein.")
        }
        if (!ShizukuRunner.isReady()) {
            return LockOutcome(false, "Shizuku nahi chal raha ya ijazat nahi — pehle Shizuku Start karein aur ijazat dein.")
        }
        val prefs = Prefs(context)
        if (prefs.lockActive) {
            return LockOutcome(false, "Pehle se locked hai (PID " + prefs.lockPid + "). Pehle Unlock karein.")
        }
        // Touch node: cached first, else detect.
        var touchNode = prefs.touchNode
        if (touchNode.isNullOrBlank() || ShizukuRunner.runShell("test -e " + touchNode + " && echo OK").stdout.trim() != "OK") {
            val (detected, debug) = detectTouchNode()
            if (detected == null) {
                return LockOutcome(false, "Touchscreen node nahi mila:\n" + debug)
            }
            touchNode = detected
            prefs.touchNode = touchNode
        }
        val helper = ensureHelper(context)
        if (!helper.ok) return LockOutcome(false, helper.message)

        // v1.1.0 safety: no unlimited lock. Clamp 15s..2700s (45 min max, user order); <=0 means default 60s.
        val secs = if (seconds <= 0) 60 else seconds.coerceIn(15, 2700)
        val start = ShizukuRunner.runShell(
            HELPER_PATH + " " + touchNode + " " + secs + " " + STATUS_FILE +
                " > " + LOG_FILE + " 2>&1 & echo $!"
        )
        val pid = start.stdout.trim().toLongOrNull()
        if (pid == null || pid <= 0) {
            return LockOutcome(false, "Grab process start nahi hua: " + start.stdout.trim() + " " + start.stderr.trim())
        }
        // Give the helper a moment to grab, then verify the status file.
        try { Thread.sleep(1500) } catch (e: InterruptedException) { /* ignore */ }
        var grabStatus = readStatusFile()
        if (grabStatus == null || !grabStatus.startsWith("GRABBED")) {
            try { Thread.sleep(1500) } catch (e: InterruptedException) { /* ignore */ }
            grabStatus = readStatusFile()
        }
        if (grabStatus == null || !grabStatus.startsWith("GRABBED")) {
            val log = ShizukuRunner.runShell("cat " + LOG_FILE + " 2>/dev/null").stdout.trim()
            ShizukuRunner.runShell("kill -9 " + pid + " 2>/dev/null")
            return LockOutcome(false, "Grab nahi hua. Status: " + (grabStatus ?: "kuch nahi") + "\nLog: " + log)
        }
        prefs.lockActive = true
        prefs.lockPid = pid
        prefs.lockNode = touchNode
        prefs.lockReleaseAt = System.currentTimeMillis() + secs * 1000L
        vibrate(context)
        prefs.lastStatusText = "LOCKED hai — bahar ka touch band, agent ka tap chalu. Node: " + touchNode + ", PID: " + pid
        TouchLockService.start(context)
        return LockOutcome(true, "Locked. Node: " + touchNode + ", PID: " + pid + ", auto-release: " + secs + " sec", touchNode, pid)
    }

    /**
     * v1.2.2 watchdog re-grab: lock ke doran grab chute (helper mar jaye)
     * to foran dobara grab karo, chahe pattern screen ho ya screen off.
     * Keyguard/screen-off check yahan NAHI hai — woh sirf naye lock ke
     * liye hai. Asal release time barqarar rehta hai, timer barhta nahi.
     */
    fun relockForWatchdog(context: Context): Boolean {
        val prefs = Prefs(context)
        if (!prefs.lockActive) return false
        val remainMs = prefs.lockReleaseAt - System.currentTimeMillis()
        if (remainMs <= 3000L) return false
        if (!ShizukuRunner.isReady()) return false
        val touchNode = prefs.lockNode.ifBlank { prefs.touchNode ?: "" }
        if (touchNode.isBlank()) return false
        val helper = ensureHelper(context)
        if (!helper.ok) return false
        val secs = ((remainMs + 999L) / 1000L).toInt().coerceIn(15, 2700)
        val start = ShizukuRunner.runShell(
            HELPER_PATH + " " + touchNode + " " + secs + " " + STATUS_FILE +
                " > " + LOG_FILE + " 2>&1 & echo $!"
        )
        val pid = start.stdout.trim().toLongOrNull() ?: return false
        if (pid <= 0) return false
        try { Thread.sleep(1500) } catch (e: InterruptedException) { }
        var grabStatus = readStatusFile()
        if (grabStatus == null || !grabStatus.startsWith("GRABBED")) {
            try { Thread.sleep(1500) } catch (e: InterruptedException) { }
            grabStatus = readStatusFile()
        }
        if (grabStatus == null || !grabStatus.startsWith("GRABBED")) {
            ShizukuRunner.runShell("kill -9 " + pid + " 2>/dev/null")
            return false
        }
        prefs.lockPid = pid
        prefs.lastStatusText = "LOCKED hai — grab dobara lag gaya (watchdog), touch band hai."
        return true
    }

    /** Release the lock (SIGTERM, then SIGKILL if needed). */
    fun unlock(context: Context, reason: String): SimpleOutcome {
        val prefs = Prefs(context)
        val pid = prefs.lockPid
        if (!prefs.lockActive && pid <= 0) {
            return SimpleOutcome(true, "Pehle se unlocked hai.")
        }
        var released = false
        var detail = ""
        if (pid > 0) {
            ShizukuRunner.runShell("kill " + pid + " 2>/dev/null")
            try { Thread.sleep(1000) } catch (e: InterruptedException) { /* ignore */ }
            val status = readStatusFile()
            if (status != null && status.startsWith("RELEASED")) {
                released = true
                detail = "status: RELEASED"
            } else if (!isProcessAlive(pid)) {
                // Process gone = kernel ne grab khud release kar di (fd band).
                released = true
                detail = "process band ho gaya (grab kernel ne release kar di)"
            } else {
                ShizukuRunner.runShell("kill -9 " + pid + " 2>/dev/null")
                try { Thread.sleep(500) } catch (e: InterruptedException) { /* ignore */ }
                if (!isProcessAlive(pid)) {
                    released = true
                    detail = "process ko force band kiya (grab release)"
                } else {
                    detail = "process abhi bhi chal raha hai (PID " + pid + ")"
                }
            }
        } else {
            released = true
            detail = "koi grab process nahi tha"
        }
        prefs.lockActive = false
        prefs.lockPid = 0L
        prefs.lockNode = ""
        prefs.lockReleaseAt = 0L
        prefs.lastStatusText = if (released) {
            "Unlocked hai (" + reason + "). Touch wapas normal hai."
        } else {
            "Unlock NAHI hua (" + reason + "): " + detail + " — dobara Unlock dabayein."
        }
        try {
            context.stopService(android.content.Intent(context, TouchLockService::class.java))
        } catch (e: Exception) {
            // ignore
        }
        if (released) vibrate(context)
        return SimpleOutcome(released, prefs.lastStatusText)
    }

    fun vibrate(context: Context) {
        try {
            if (!Prefs(context).vibrate) return
            val v = context.getSystemService(Context.VIBRATOR_SERVICE) as android.os.Vibrator
            if (Build.VERSION.SDK_INT >= 26) {
                v.vibrate(android.os.VibrationEffect.createOneShot(120L, android.os.VibrationEffect.DEFAULT_AMPLITUDE))
            } else {
                @Suppress("DEPRECATION") v.vibrate(120L)
            }
        } catch (e: Exception) { /* ignore */ }
    }

    /** Current grab status from the status file, or null if unreadable. */
    fun readStatusFile(): String? {
        val r = ShizukuRunner.runShell("cat " + STATUS_FILE + " 2>/dev/null")
        val t = r.stdout.trim()
        return if (t.isEmpty()) null else t
    }

    fun isProcessAlive(pid: Long): Boolean {
        if (pid <= 0) return false
        val r = ShizukuRunner.runShell("kill -0 " + pid + " 2>/dev/null && echo ALIVE")
        return r.stdout.contains("ALIVE")
    }

    /** Fire one injected tap (InputManager path — must keep working while grabbed). */
    fun injectedTap(x: Int, y: Int): Boolean {
        val r = ShizukuRunner.runShell("input tap " + x + " " + y)
        return r.code == 0
    }
}
