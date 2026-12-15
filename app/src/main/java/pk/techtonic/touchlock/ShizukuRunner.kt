package pk.techtonic.touchlock

import android.content.Context
import android.content.pm.PackageManager
import android.os.Parcel
import moe.shizuku.server.IShizukuService
import rikka.shizuku.Shizuku
import rikka.shizuku.ShizukuRemoteProcess
import java.io.BufferedReader
import java.io.InputStream
import java.io.InputStreamReader

object ShizukuRunner {

    @Volatile
    private var appContext: Context? = null

    /**
     * Remember the application context so error messages can be built in
     * the selected UI language. Called from every entry point
     * (MainActivity, TouchLockService, GrabReceiver, TouchLockController).
     */
    fun init(context: Context) {
        appContext = context.applicationContext
    }

    private fun str(resId: Int, vararg args: Any): String {
        val ctx = appContext ?: return ""
        return LocaleHelper.localized(ctx).getString(resId, *args)
    }

    fun isBinderAlive(): Boolean {
        return try {
            Shizuku.pingBinder()
        } catch (e: Exception) {
            false
        }
    }

    fun hasPermission(): Boolean {
        return try {
            Shizuku.checkSelfPermission() == PackageManager.PERMISSION_GRANTED
        } catch (e: Exception) {
            false
        }
    }

    fun isReady(): Boolean = isBinderAlive() && hasPermission()

    fun requestPermission(requestCode: Int) {
        try {
            Shizuku.requestPermission(requestCode)
        } catch (e: Exception) {
            // binder not ready; caller shows guidance
        }
    }

    /**
     * Runs a shell script through Shizuku and returns stdout + stderr.
     *
     * Shizuku API 13.x made Shizuku.newProcess private, so the process is
     * started on the service binder directly (aidl artifact, compile dep of
     * the api artifact) and wrapped with ShizukuRemoteProcess.CREATOR,
     * which re-reads the remote binder from a Parcel.
     * (Donor pattern from Phone Free — proven on this user's phone.)
     */
    fun runShell(script: String): ShellResult {
        return try {
            val process = startRemoteProcess(script) ?: return ShellResult(-1, "", str(R.string.err_shizuku_binder))
            val out = readAll(process.inputStream)
            val err = readAll(process.errorStream)
            val code = process.waitFor()
            ShellResult(code, out, err)
        } catch (e: Exception) {
            ShellResult(-1, "", e.message ?: str(R.string.err_shizuku_generic))
        }
    }

    /**
     * Runs a shell script through Shizuku, streaming [input] bytes into the
     * process stdin before reading its output. Used to copy the grab helper
     * binary into /data/local/tmp without depending on `unzip` on the phone:
     * the script is `cat > <file> && chmod 700 <file>` and the binary bytes
     * are the stdin.
     */
    fun runShellWithStdin(script: String, input: InputStream): ShellResult {
        return try {
            val process = startRemoteProcess(script) ?: return ShellResult(-1, "", str(R.string.err_shizuku_binder))
            try {
                val outStream = process.outputStream
                val buf = ByteArray(8192)
                var n: Int
                while (input.read(buf).also { n = it } >= 0) {
                    if (n == 0) continue
                    outStream.write(buf, 0, n)
                }
                outStream.flush()
                outStream.close()
            } catch (e: Exception) {
                return ShellResult(-1, "", str(R.string.err_stdin_write, e.message ?: ""))
            }
            val out = readAll(process.inputStream)
            val err = readAll(process.errorStream)
            val code = process.waitFor()
            ShellResult(code, out, err)
        } catch (e: Exception) {
            ShellResult(-1, "", e.message ?: str(R.string.err_shizuku_generic))
        }
    }

    /** Start a long-running shell stream (getevent key watcher). Caller owns the process. */
    fun startShellStream(script: String): Process? {
        return try { startRemoteProcess(script) } catch (e: Exception) { null }
    }

    private fun startRemoteProcess(script: String): Process? {
        val binder = Shizuku.getBinder() ?: return null
        val service = IShizukuService.Stub.asInterface(binder)
        val remote = service.newProcess(arrayOf("sh", "-c", script), null, null)
        val parcel = Parcel.obtain()
        parcel.writeStrongBinder(remote.asBinder())
        parcel.setDataPosition(0)
        val process = ShizukuRemoteProcess.CREATOR.createFromParcel(parcel)
        parcel.recycle()
        return process
    }

    private fun readAll(stream: java.io.InputStream): String {
        val sb = StringBuilder()
        try {
            val reader = BufferedReader(InputStreamReader(stream))
            var line: String?
            while (reader.readLine().also { line = it } != null) {
                sb.append(line).append('\n')
            }
        } catch (e: Exception) {
            // ignore read errors
        }
        return sb.toString()
    }

    data class ShellResult(val code: Int, val stdout: String, val stderr: String)
}
