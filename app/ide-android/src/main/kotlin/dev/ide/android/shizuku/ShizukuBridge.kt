package dev.ide.android.shizuku

import android.content.ComponentName
import android.content.Context
import android.content.ServiceConnection
import android.content.pm.PackageManager
import android.os.IBinder
import android.os.ParcelFileDescriptor
import dev.ide.core.adb.AdbDeviceOps
import dev.ide.ui.backend.AdbQuickAction
import dev.ide.ui.backend.ShizukuUiState
import rikka.shizuku.Shizuku
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Host bridge to the official Shizuku API (`dev.rikka.shizuku:api` 13.1.5).
 * Provides ADB-less silent APK install, quick package tools, and `am instrument` fallback when the user has
 * Shizuku running and explicitly grants permission. Fails closed and falls back cleanly whenever unavailable.
 */
object ShizukuBridge {
    const val SHIZUKU_PACKAGE = "moe.shizuku.privileged.api"
    const val REQUEST_CODE_PERMISSION = 4102

    private val initialized = AtomicBoolean(false)
    private val listeners = CopyOnWriteArrayList<(ShizukuUiState) -> Unit>()

    @Volatile private var service: IShizukuShellService? = null
    @Volatile private var appCtx: Context? = null
    @Volatile private var lastState: ShizukuUiState = ShizukuUiState()

    private val binderReceivedListener = Shizuku.OnBinderReceivedListener { refresh() }
    private val binderDeadListener = Shizuku.OnBinderDeadListener {
        service = null
        refresh()
    }
    private val permissionListener = Shizuku.OnRequestPermissionResultListener { reqCode, _ ->
        if (reqCode == REQUEST_CODE_PERMISSION) refresh()
    }

    fun init(context: Context) {
        appCtx = context.applicationContext
        if (initialized.compareAndSet(false, true)) {
            runCatching { Shizuku.addBinderReceivedListenerSticky(binderReceivedListener) }
            runCatching { Shizuku.addBinderDeadListener(binderDeadListener) }
            runCatching { Shizuku.addRequestPermissionResultListener(permissionListener) }
        }
        refresh()
    }

    fun addListener(listener: (ShizukuUiState) -> Unit): () -> Unit {
        listeners += listener
        listener(lastState)
        return { listeners.remove(listener) }
    }

    fun currentState(): ShizukuUiState = lastState

    fun refresh(context: Context? = appCtx): ShizukuUiState {
        val ctx = context?.applicationContext ?: appCtx
        val installed = ctx != null && runCatching {
            ctx.packageManager.getPackageInfo(SHIZUKU_PACKAGE, 0)
        }.isSuccess
        val running = runCatching { Shizuku.pingBinder() }.getOrDefault(false)
        val granted = running && runCatching {
            !Shizuku.isPreV11() && Shizuku.checkSelfPermission() == PackageManager.PERMISSION_GRANTED
        }.getOrDefault(false)
        val bound = service?.asBinder()?.isBinderAlive == true
        val summary = when {
            !installed -> "Shizuku app not installed (optional — for pairing-free silent installs)"
            !running -> "Shizuku installed, service not running"
            !granted -> "Shizuku running — tap Grant Permission"
            bound -> "Shizuku active & shell service ready"
            else -> "Shizuku ready (permission granted)"
        }
        val state = ShizukuUiState(
            installed = installed,
            running = running,
            permissionGranted = granted,
            serviceBound = bound,
            statusSummary = summary,
        )
        lastState = state
        for (l in listeners) l(state)
        return state
    }

    fun requestPermission(): Boolean {
        val running = runCatching { Shizuku.pingBinder() }.getOrDefault(false)
        if (!running) {
            refresh()
            return false
        }
        return runCatching {
            if (Shizuku.isPreV11()) return@runCatching false
            if (Shizuku.checkSelfPermission() == PackageManager.PERMISSION_GRANTED) {
                refresh()
                return@runCatching true
            }
            if (Shizuku.shouldShowRequestPermissionRationale()) {
                refresh()
            }
            Shizuku.requestPermission(REQUEST_CODE_PERMISSION)
            true
        }.getOrDefault(false)
    }

    fun isReady(context: Context? = appCtx): Boolean {
        if (context != null) appCtx = context.applicationContext
        val running = runCatching { Shizuku.pingBinder() }.getOrDefault(false)
        if (!running) return false
        return runCatching {
            !Shizuku.isPreV11() && Shizuku.checkSelfPermission() == PackageManager.PERMISSION_GRANTED
        }.getOrDefault(false)
    }

    private fun ensureService(context: Context, timeoutMs: Long = 4_000L): IShizukuShellService? {
        val existing = service
        if (existing != null && runCatching { existing.asBinder().isBinderAlive }.getOrDefault(false)) {
            return existing
        }
        if (!isReady(context)) return null

        val latch = CountDownLatch(1)
        val args = Shizuku.UserServiceArgs(ComponentName(context, ShizukuShellService::class.java))
            .daemon(false)
            .processNameSuffix("shizuku_shell")
            .debuggable(false)
            .version(1)

        val conn = object : ServiceConnection {
            override fun onServiceConnected(name: ComponentName?, binder: IBinder?) {
                service = if (binder != null && binder.pingBinder()) {
                    IShizukuShellService.Stub.asInterface(binder)
                } else null
                refresh(context)
                latch.countDown()
            }

            override fun onServiceDisconnected(name: ComponentName?) {
                service = null
                refresh(context)
            }
        }
        return try {
            Shizuku.bindUserService(args, conn)
            latch.await(timeoutMs, TimeUnit.MILLISECONDS)
            service
        } catch (_: Throwable) {
            null
        }
    }

    /** Silently install [apk] using Shizuku's UID over a Binder ParcelFileDescriptor. Returns false to fall back. */
    fun installApk(context: Context, apk: Path, log: (String) -> Unit): Boolean {
        if (!isReady(context)) return false
        val svc = ensureService(context) ?: return false
        return try {
            val size = Files.size(apk)
            ParcelFileDescriptor.open(apk.toFile(), ParcelFileDescriptor.MODE_READ_ONLY).use { pfd ->
                val result = svc.installApkFd(pfd, size)
                if (result == "Success") {
                    true
                } else {
                    log("Shizuku install declined ($result); falling back…")
                    false
                }
            }
        } catch (t: Throwable) {
            log("Shizuku install failed (${t.message ?: t::class.simpleName}); falling back…")
            false
        }
    }

    fun launchPackage(context: Context, packageName: String): Boolean {
        val svc = ensureService(context) ?: return false
        val q = AdbDeviceOps.shellQuote(packageName)
        return runCatching {
            svc.execCommand("monkey -p $q -c android.intent.category.LAUNCHER 1 >/dev/null 2>&1") == 0
        }.getOrDefault(false)
    }

    fun runQuickAction(context: Context, action: AdbQuickAction, packageName: String, extra: String): Result<String> {
        val svc = ensureService(context) ?: return Result.failure(IllegalStateException("Shizuku service is not ready"))
        val pkg = packageName.trim()
        if (pkg.isEmpty() && action != AdbQuickAction.OPEN_DEEP_LINK) {
            return Result.failure(IllegalArgumentException("Enter a package name first."))
        }
        val qPkg = AdbDeviceOps.shellQuote(pkg)
        val cmd = when (action) {
            AdbQuickAction.LAUNCH_APP -> "monkey -p $qPkg -c android.intent.category.LAUNCHER 1"
            AdbQuickAction.FORCE_STOP -> "am force-stop $qPkg"
            AdbQuickAction.CLEAR_DATA -> "pm clear $qPkg"
            AdbQuickAction.GRANT_ALL_PERMS -> {
                val dump = runCatching { svc.execCapture("dumpsys package $qPkg") }.getOrDefault("")
                val perms = dump.lineSequence()
                    .map { it.trim() }
                    .filter { it.startsWith("android.permission.") && it.contains("granted=false") }
                    .map { it.substringBefore(':').trim() }
                    .distinct()
                    .toList()
                if (perms.isEmpty()) return Result.success("No denied runtime permissions found for $pkg (via Shizuku).")
                var ok = 0
                for (p in perms) {
                    if (runCatching { svc.execCommand("pm grant $qPkg ${AdbDeviceOps.shellQuote(p)}") }.getOrDefault(-1) == 0) {
                        ok++
                    }
                }
                return Result.success("Granted $ok/${perms.size} runtime permission(s) via Shizuku.")
            }
            AdbQuickAction.OPEN_DEEP_LINK -> {
                val uri = extra.trim().ifEmpty { return Result.failure(IllegalArgumentException("Enter a URI/deep link.")) }
                "am start -a android.intent.action.VIEW -d ${AdbDeviceOps.shellQuote(uri)}"
            }
        }
        return runCatching {
            val out = svc.execCapture(cmd).trim()
            if (out.isBlank()) "Done via Shizuku." else out
        }
    }

    fun execCapture(context: Context, command: String): Result<String> {
        val svc = ensureService(context) ?: return Result.failure(IllegalStateException("Shizuku service is not ready"))
        return runCatching { svc.execCapture(command) }
    }
}
