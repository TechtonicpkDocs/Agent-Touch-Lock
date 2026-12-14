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
    fun detectTouchNode(context: Context): Pair<String?, String> {
        ShizukuRunner.init(context)
        val ctx = LocaleHelper.localized(context)
        val result = ShizukuRunner.runShell("getevent -p")
        if (result.code != 0) {
            return Pair(null, ctx.getString(R.string.err_getevent_failed, LocaleHelper.num(ctx, result.code), result.stderr.trim()))
        }
        val out = result.stdout
        if (out.isBlank()) return Pair(null, ctx.getString(R.string.err_getevent_empty))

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
                candidates.append(ctx.getString(R.string.candidate_line, path, curName, LocaleHelper.num(ctx, score)))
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
            return Pair(null, ctx.getString(R.string.err_node_not_found, LocaleHelper.num(ctx, deviceCount), candidates.toString()))
        }
        return Pair(bestPath, ctx.getString(R.string.debug_devices, LocaleHelper.num(ctx, deviceCount), candidates.toString()))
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
        ShizukuRunner.init(context)
        val ctx = LocaleHelper.localized(context)
        val abi = pickAbi() ?: return SimpleOutcome(false, ctx.getString(R.string.err_abi_unsupported, Build.SUPPORTED_ABIS.joinToString(",")))
        val assetPath = "touchlock-grab/" + abi + "/touchlock-grab"
        val assetStream = try {
            context.assets.open(assetPath)
        } catch (e: Exception) {
            return SimpleOutcome(false, ctx.getString(R.string.err_helper_asset_open, assetPath, e.message ?: ""))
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
            return SimpleOutcome(false, ctx.getString(R.string.err_helper_copy, LocaleHelper.num(ctx, copy.code), copy.stderr.trim()))
        }
        if (streamedBytes <= 0) {
            return SimpleOutcome(false, ctx.getString(R.string.err_helper_empty, assetPath))
        }
        val sizeCheck = ShizukuRunner.runShell("stat -c %s " + HELPER_PATH + " 2>/dev/null || ls -l " + HELPER_PATH)
        val sizeText = sizeCheck.stdout.trim()
        if (!sizeText.contains(streamedBytes.toString())) {
            return SimpleOutcome(false, ctx.getString(R.string.err_helper_size, LocaleHelper.num(ctx, streamedBytes), sizeText))
        }
        val runCheck = ShizukuRunner.runShell(HELPER_PATH)
        if (runCheck.code != 1 || !runCheck.stderr.contains("usage:")) {
            return SimpleOutcome(false, ctx.getString(R.string.err_helper_not_run, LocaleHelper.num(ctx, runCheck.code), runCheck.stderr.trim()))
        }
        return SimpleOutcome(true, ctx.getString(R.string.helper_ready, abi, LocaleHelper.num(ctx, streamedBytes)))
    }

    /** Engage the lock for [seconds] (0 = hold until released). */
    fun lock(context: Context, seconds: Int): LockOutcome {
        ShizukuRunner.init(context)
        val ctx = LocaleHelper.localized(context)
        val km = context.getSystemService(Context.KEYGUARD_SERVICE) as KeyguardManager
        if (km.isKeyguardLocked) {
            return LockOutcome(false, ctx.getString(R.string.err_keyguard))
        }
        val pm = context.getSystemService(Context.POWER_SERVICE) as PowerManager
        if (!pm.isInteractive) {
            return LockOutcome(false, ctx.getString(R.string.err_screen_off))
        }
        if (!ShizukuRunner.isReady()) {
            return LockOutcome(false, ctx.getString(R.string.err_shizuku_not_ready))
        }
        val prefs = Prefs(context)
        if (prefs.lockActive) {
            return LockOutcome(false, ctx.getString(R.string.err_already_locked, LocaleHelper.num(ctx, prefs.lockPid)))
        }
        // Touch node: cached first, else detect.
        var touchNode = prefs.touchNode
        if (touchNode.isNullOrBlank() || ShizukuRunner.runShell("test -e " + touchNode + " && echo OK").stdout.trim() != "OK") {
            val (detected, debug) = detectTouchNode(context)
            if (detected == null) {
                return LockOutcome(false, ctx.getString(R.string.err_node_not_found_debug, debug))
            }
            touchNode = detected
            prefs.touchNode = touchNode
        }
        val helper = ensureHelper(context)
        if (!helper.ok) return LockOutcome(false, helper.message)

        // v1.1.0 safety: no unlimited lock. Clamp 15s..10800s (180 min max, v1.4.0 user order for long movies); <=0 means default 60s.
        val secs = if (seconds <= 0) 60 else seconds.coerceIn(15, 10800)
        val start = ShizukuRunner.runShell(
            HELPER_PATH + " " + touchNode + " " + secs + " " + STATUS_FILE +
                " > " + LOG_FILE + " 2>&1 & echo $!"
        )
        val pid = start.stdout.trim().toLongOrNull()
        if (pid == null || pid <= 0) {
            return LockOutcome(false, ctx.getString(R.string.err_grab_start, start.stdout.trim(), start.stderr.trim()))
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
            return LockOutcome(false, ctx.getString(R.string.err_grab_failed, grabStatus ?: ctx.getString(R.string.status_none), log))
        }
        prefs.delayLockAt = 0L
        prefs.delayLockSeconds = 0
        prefs.lockActive = true
        prefs.lockPid = pid
        prefs.lockNode = touchNode
        prefs.lockReleaseAt = System.currentTimeMillis() + secs * 1000L
        vibrate(context)
        prefs.lastStatusText = ctx.getString(R.string.status_locked_detail, touchNode, LocaleHelper.num(ctx, pid))
        TouchLockService.start(context)
        return LockOutcome(true, ctx.getString(R.string.lock_success, touchNode, LocaleHelper.num(ctx, pid), LocaleHelper.num(ctx, secs)), touchNode, pid)
    }

    /**
     * v1.2.2 watchdog re-grab: if the grab drops during a lock (helper
     * dies), re-grab immediately, whether the pattern screen is showing
     * or the screen is off. There is NO keyguard/screen-off check here —
     * that is only for a new lock. The original release time is kept;
     * the timer never grows.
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
        val secs = ((remainMs + 999L) / 1000L).toInt().coerceIn(15, 10800)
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
        prefs.lastStatusText = LocaleHelper.localized(context).getString(R.string.status_watchdog_relocked)
        return true
    }

    /** Release the lock (SIGTERM, then SIGKILL if needed). */
    fun unlock(context: Context, reason: String): SimpleOutcome {
        ShizukuRunner.init(context)
        val ctx = LocaleHelper.localized(context)
        val prefs = Prefs(context)
        val pid = prefs.lockPid
        if (!prefs.lockActive && pid <= 0) {
            return SimpleOutcome(true, ctx.getString(R.string.already_unlocked))
        }
        var released = false
        var detail = ""
        if (pid > 0) {
            ShizukuRunner.runShell("kill " + pid + " 2>/dev/null")
            try { Thread.sleep(1000) } catch (e: InterruptedException) { /* ignore */ }
            val status = readStatusFile()
            if (status != null && status.startsWith("RELEASED")) {
                released = true
                detail = ctx.getString(R.string.detail_released)
            } else if (!isProcessAlive(pid)) {
                // Process gone = the kernel released the grab itself (fd closed).
                released = true
                detail = ctx.getString(R.string.detail_process_gone)
            } else {
                ShizukuRunner.runShell("kill -9 " + pid + " 2>/dev/null")
                try { Thread.sleep(500) } catch (e: InterruptedException) { /* ignore */ }
                if (!isProcessAlive(pid)) {
                    released = true
                    detail = ctx.getString(R.string.detail_force_killed)
                } else {
                    detail = ctx.getString(R.string.detail_still_running, LocaleHelper.num(ctx, pid))
                }
            }
        } else {
            released = true
            detail = ctx.getString(R.string.detail_no_process)
        }
        prefs.lockActive = false
        prefs.lockPid = 0L
        prefs.lockNode = ""
        prefs.lockReleaseAt = 0L
        prefs.delayLockAt = 0L
        prefs.delayLockSeconds = 0
        prefs.lastStatusText = if (released) {
            ctx.getString(R.string.status_unlocked_reason, reason)
        } else {
            ctx.getString(R.string.status_unlock_failed, reason, detail)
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
