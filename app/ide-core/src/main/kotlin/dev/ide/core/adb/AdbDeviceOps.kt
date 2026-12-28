package dev.ide.core.adb

import java.io.Closeable
import java.io.File
import java.nio.file.Path
import kotlin.concurrent.thread

/**
 * High-level ADB actions shared between the Android UI bridge and the isolated `:build` daemon installer:
 * app launching, instrumented test execution (`am instrument`), package quick-tools, and interactive shell
 * sessions (both ADB remote shell and local POSIX shell).
 */
object AdbDeviceOps {

    /** Resolves [packageName]'s launcher activity and opens it, or falls back to `monkey`. */
    fun launchApp(client: AdbClient, packageName: String, extras: Map<String, Any> = emptyMap(), log: (String) -> Unit = {}) {
        val resolved = client.execShell(
            "cmd package resolve-activity --brief -c android.intent.category.LAUNCHER ${shellQuote(packageName)}",
        )
        val component = resolved.lineSequence().map { it.trim() }.lastOrNull { '/' in it && it.startsWith(packageName) }
        val extraFlags = buildString {
            for ((k, v) in extras) {
                when (v) {
                    is Boolean -> append(" --ez ").append(shellQuote(k)).append(' ').append(v)
                    is Int -> append(" --ei ").append(shellQuote(k)).append(' ').append(v)
                    is Long -> append(" --el ").append(shellQuote(k)).append(' ').append(v)
                    else -> append(" --es ").append(shellQuote(k)).append(' ').append(shellQuote(v.toString()))
                }
            }
        }
        val out = if (component != null) {
            client.execShell("am start -n ${shellQuote(component)}$extraFlags")
        } else {
            client.execShell("monkey -p ${shellQuote(packageName)} -c android.intent.category.LAUNCHER 1")
        }
        when {
            "No activities found" in out -> log("Installed. $packageName has no launcher activity.")
            "Error" !in out -> log("Launched $packageName via Wireless ADB.")
            else -> log("Installed, launch warning: ${out.trim().lineSequence().lastOrNull().orEmpty()}")
        }
    }

    /** Installs [appApk] + [testApk] and streams `am instrument -r -w` output line by line to [onLine]. */
    fun runInstrumentation(
        client: AdbClient,
        appApk: Path,
        appPackage: String,
        testApk: Path,
        testPackage: String,
        runner: String,
        args: List<Pair<String, String>>,
        log: (String) -> Unit,
        onLine: (String) -> Unit,
    ): Boolean {
        if (!client.installApk(appApk, log)) return false
        if (!client.installApk(testApk, log)) return false
        log("Running instrumented tests for $appPackage via Wireless ADB…")
        val argFlags = args.joinToString(" ") { (k, v) -> "-e ${shellQuote(k)} ${shellQuote(v)}" }
        val cmd = buildString {
            append("am instrument -r -w ")
            if (argFlags.isNotEmpty()) append(argFlags).append(' ')
            append(shellQuote("$testPackage/$runner"))
        }
        val lineBuf = StringBuilder()
        client.execShell(cmd) { chunk ->
            for (ch in chunk) {
                if (ch == '\n') {
                    onLine(lineBuf.toString().trimEnd('\r'))
                    lineBuf.setLength(0)
                } else {
                    lineBuf.append(ch)
                }
            }
        }
        if (lineBuf.isNotEmpty()) onLine(lineBuf.toString().trimEnd('\r'))
        return true
    }

    fun forceStop(client: AdbClient, packageName: String): String {
        client.execShell("am force-stop ${shellQuote(packageName)}")
        return "Force-stopped $packageName."
    }

    fun clearData(client: AdbClient, packageName: String): String {
        val out = client.execShell("pm clear ${shellQuote(packageName)}").trim()
        return if ("Success" in out) "Cleared app data for $packageName." else out.ifEmpty { "pm clear finished." }
    }

    fun grantDeclaredPermissions(client: AdbClient, packageName: String): String {
        val cmd = "dumpsys package ${shellQuote(packageName)} | " +
            "grep -o 'android\\.permission\\.[A-Z0-9_]*' | sort -u | " +
            "while read p; do pm grant ${shellQuote(packageName)} \"\$p\" 2>/dev/null; done"
        client.execShell(cmd)
        return "Requested runtime permissions granted for $packageName."
    }

    fun openDeepLink(client: AdbClient, uri: String, packageName: String? = null): String {
        val pkgFlag = packageName?.trim()?.takeIf { it.isNotEmpty() }?.let { " -p ${shellQuote(it)}" }.orEmpty()
        val out = client.execShell("am start -a android.intent.action.VIEW -d ${shellQuote(uri)}$pkgFlag").trim()
        return out.ifEmpty { "Dispatched $uri." }
    }

    /** Opens an interactive streaming ADB PTY session (`shell:`), forwarding output chunks to [onOutput]. */
    fun openAdbShellSession(client: AdbClient, onOutput: (String) -> Unit): InteractiveShellHandle {
        val stream = client.openStream("shell:")
        val reader = thread(isDaemon = true, name = "adb-shell-in") {
            try {
                while (true) {
                    val chunk = stream.readChunk() ?: break
                    if (chunk.isNotEmpty()) onOutput(String(chunk, Charsets.UTF_8))
                }
            } catch (_: Exception) {
            } finally {
                onOutput("\n[ADB shell closed]\n")
            }
        }
        return object : InteractiveShellHandle {
            override fun send(text: String) {
                stream.write(text.toByteArray(Charsets.UTF_8))
            }

            override fun sendCtrlC() {
                stream.write(byteArrayOf(0x03))
            }

            override fun close() {
                runCatching { stream.close() }
                runCatching { reader.interrupt() }
            }
        }
    }

    /** Starts a local interactive shell (`/system/bin/sh` on Android, `/bin/sh` on JVM), no root/ADB needed. */
    fun openLocalShellSession(workDir: File?, onOutput: (String) -> Unit): InteractiveShellHandle {
        val shellBin = if (File("/system/bin/sh").exists()) "/system/bin/sh" else "/bin/sh"
        val proc = ProcessBuilder(shellBin)
            .apply {
                if (workDir != null && workDir.isDirectory) directory(workDir)
                redirectErrorStream(true)
            }
            .start()
        val out = proc.outputStream
        val reader = thread(isDaemon = true, name = "local-shell-in") {
            try {
                val buf = ByteArray(4096)
                val inp = proc.inputStream
                while (true) {
                    val n = inp.read(buf)
                    if (n < 0) break
                    if (n > 0) onOutput(String(buf, 0, n, Charsets.UTF_8))
                }
            } catch (_: Exception) {
            } finally {
                onOutput("\n[Local shell exited]\n")
            }
        }
        return object : InteractiveShellHandle {
            override fun send(text: String) {
                synchronized(out) {
                    // Non-PTY fallback pipe has no ICRNL line discipline, so map CR to LF.
                    out.write(text.replace('\r', '\n').toByteArray(Charsets.UTF_8))
                    out.flush()
                }
            }

            override fun sendCtrlC() {
                synchronized(out) {
                    out.write(byteArrayOf(0x03))
                    out.flush()
                }
            }

            override fun close() {
                runCatching { out.close() }
                runCatching { proc.destroyForcibly() }
                runCatching { reader.interrupt() }
            }
        }
    }

    interface InteractiveShellHandle : Closeable {
        fun send(text: String)
        fun sendCtrlC()
        fun resize(rows: Int, cols: Int) {}
    }

    fun shellQuote(s: String): String = "'" + s.replace("'", "'\"'\"'") + "'"
}
