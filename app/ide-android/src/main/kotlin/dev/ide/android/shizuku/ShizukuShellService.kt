package dev.ide.android.shizuku

import android.os.ParcelFileDescriptor
import java.io.BufferedReader
import java.io.InputStreamReader
import kotlin.system.exitProcess

/**
 * Runs inside Shizuku's privileged user-service process (`shell` or `root` uid) when bound via
 * `Shizuku.bindUserService`. Streams APK bytes across Binder using [ParcelFileDescriptor] so private app
 * storage never blocks `pm install`.
 */
class ShizukuShellService : IShizukuShellService.Stub() {

    override fun destroy() {
        exitProcess(0)
    }

    override fun execCommand(command: String): Int {
        return try {
            val proc = ProcessBuilder("sh", "-c", command)
                .redirectErrorStream(true)
                .start()
            proc.inputStream.bufferedReader().use { it.readText() }
            proc.waitFor()
        } catch (_: Throwable) {
            -1
        }
    }

    override fun execCapture(command: String): String {
        return try {
            val proc = ProcessBuilder("sh", "-c", command)
                .redirectErrorStream(true)
                .start()
            val out = BufferedReader(InputStreamReader(proc.inputStream)).use { reader ->
                buildString {
                    val buf = CharArray(4096)
                    var total = 0
                    while (true) {
                        val n = reader.read(buf)
                        if (n <= 0) break
                        val take = minOf(n, MAX_CAPTURE_CHARS - total)
                        if (take > 0) {
                            append(buf, 0, take)
                            total += take
                        }
                        if (total >= MAX_CAPTURE_CHARS) break
                    }
                }
            }
            val code = proc.waitFor()
            if (code == 0 || out.isNotBlank()) out else "exit=$code"
        } catch (t: Throwable) {
            "ERROR: ${t.message ?: t::class.simpleName}"
        }
    }

    override fun installApkFd(pfd: ParcelFileDescriptor?, sizeBytes: Long): String {
        if (pfd == null) return "ERROR: Null APK descriptor"
        return try {
            val cmd = if (sizeBytes > 0L) {
                listOf("pm", "install", "-r", "-d", "-S", sizeBytes.toString())
            } else {
                listOf("pm", "install", "-r", "-d")
            }
            val proc = ProcessBuilder(cmd)
                .redirectErrorStream(true)
                .start()
            ParcelFileDescriptor.AutoCloseInputStream(pfd).use { input ->
                proc.outputStream.use { out ->
                    input.copyTo(out, bufferSize = 64 * 1024)
                    out.flush()
                }
            }
            val output = proc.inputStream.bufferedReader().use { it.readText().trim() }
            val exit = proc.waitFor()
            if (exit == 0 && output.contains("Success", ignoreCase = true)) {
                "Success"
            } else {
                "ERROR ($exit): ${output.ifBlank { "pm install failed" }}"
            }
        } catch (t: Throwable) {
            "ERROR: ${t.message ?: t::class.simpleName}"
        }
    }

    companion object {
        private const val MAX_CAPTURE_CHARS = 256 * 1024
    }
}
