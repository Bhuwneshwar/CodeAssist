package dev.ide.android.terminal

import android.os.ParcelFileDescriptor
import dev.ide.core.adb.AdbDeviceOps.InteractiveShellHandle
import java.io.File
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.concurrent.thread

/**
 * Native POSIX `forkpty()` wrapper backed by `libcodeassist_pty.so` (16 KB page aligned).
 * Gives Local Shell on Android a genuine PTY with `TERM=xterm-256color`, echo, colors, `SIGWINCH` resize,
 * `Ctrl+C` (`0x03`), `Tab` completion, and interactive CLI support.
 */
object NativePty {
    val isAvailable: Boolean by lazy {
        runCatching {
            System.loadLibrary("codeassist_pty")
            true
        }.getOrDefault(false)
    }

    @JvmStatic
    private external fun nativeOpenPty(
        cmd: String,
        args: Array<String>,
        env: Array<String>,
        workDir: String,
        rows: Int,
        cols: Int,
    ): IntArray?

    @JvmStatic
    private external fun nativeSetWindowSize(masterFd: Int, rows: Int, cols: Int): Int

    @JvmStatic
    private external fun nativeClosePty(childPid: Int)

    fun openLocalShell(
        workDir: File?,
        onOutput: (String) -> Unit,
        rows: Int = 30,
        cols: Int = 90,
    ): InteractiveShellHandle? {
        if (!isAvailable) return null
        val shell = "/system/bin/sh"
        val homeDir = workDir?.takeIf { it.isDirectory }?.absolutePath ?: "/"
        val envList = ArrayList<String>().apply {
            add("TERM=xterm-256color")
            add("COLORTERM=truecolor")
            add("HOME=$homeDir")
            add("PATH=${System.getenv("PATH") ?: "/system/bin:/system/xbin:/vendor/bin"}")
            add("LANG=C.UTF-8")
            System.getenv("LD_LIBRARY_PATH")?.takeIf { it.isNotBlank() }?.let { add("LD_LIBRARY_PATH=$it") }
            System.getenv("TMPDIR")?.takeIf { it.isNotBlank() }?.let { add("TMPDIR=$it") }
        }.toTypedArray()

        return openCommandPty(
            command = shell,
            args = arrayOf(shell, "-i"),
            env = envList,
            workDir = workDir,
            onOutput = onOutput,
            rows = rows,
            cols = cols,
        )
    }

    /**
     * Launch an arbitrary executable (such as `libproot.so` entering inbuilt Ubuntu) attached to a real
     * POSIX PTY (`forkpty`), with interactive input, `Ctrl+C`, colors, and `Tab` completion.
     */
    fun openCommandPty(
        command: String,
        args: Array<String>,
        env: Array<String>,
        workDir: File?,
        onOutput: (String) -> Unit,
        rows: Int = 30,
        cols: Int = 90,
    ): InteractiveShellHandle? {
        if (!isAvailable) return null
        val homeDir = workDir?.takeIf { it.isDirectory }?.absolutePath ?: "/"
        val pair = runCatching {
            nativeOpenPty(command, args, env, homeDir, rows, cols)
        }.getOrNull() ?: return null
        if (pair.size < 2 || pair[0] < 0 || pair[1] <= 0) return null

        val masterFd = pair[0]
        val childPid = pair[1]
        val pfd = ParcelFileDescriptor.adoptFd(masterFd)
        val input = ParcelFileDescriptor.AutoCloseInputStream(pfd)
        val output = ParcelFileDescriptor.AutoCloseOutputStream(pfd)
        val closed = AtomicBoolean(false)

        val reader = thread(isDaemon = true, name = "pty-reader-$childPid") {
            val buf = ByteArray(4096)
            try {
                while (!closed.get()) {
                    val n = input.read(buf)
                    if (n <= 0) break
                    onOutput(String(buf, 0, n, Charsets.UTF_8))
                }
            } catch (_: Throwable) {
            }
        }

        return object : InteractiveShellHandle {
            private val writeLock = Any()

            override fun send(text: String) {
                if (closed.get()) return
                runCatching {
                    synchronized(writeLock) {
                        output.write(text.toByteArray(Charsets.UTF_8))
                        output.flush()
                    }
                }.onFailure { err ->
                    onOutput("\r\n[pty write error: ${err.message ?: err::class.simpleName}]\r\n")
                }
            }

            override fun sendCtrlC() {
                if (closed.get()) return
                runCatching {
                    synchronized(writeLock) {
                        output.write(byteArrayOf(0x03))
                        output.flush()
                    }
                }.onFailure { err ->
                    onOutput("\r\n[pty ctrl-c error: ${err.message ?: err::class.simpleName}]\r\n")
                }
            }

            override fun resize(rows: Int, cols: Int) {
                if (closed.get() || rows <= 0 || cols <= 0) return
                runCatching { nativeSetWindowSize(masterFd, rows, cols) }
            }

            override fun close() {
                if (!closed.compareAndSet(false, true)) return
                runCatching { input.close() }
                runCatching { output.close() }
                runCatching { pfd.close() }
                thread(isDaemon = true, name = "pty-reaper-$childPid") {
                    runCatching { nativeClosePty(childPid) }
                    runCatching { reader.interrupt() }
                }
            }
        }
    }
}
