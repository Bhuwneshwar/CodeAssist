package dev.ide.ui.backend

import androidx.compose.runtime.staticCompositionLocalOf
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow

/** Multiplatform UI classification of a crash/error caught from a debug app without ADB. */
enum class AppCrashKindUi(val label: String, val isFatal: Boolean) {
    LAUNCH_CRASH("LAUNCH CRASH", true),
    CRASH("CRASH", true),
    ANR("ANR", true),
    NATIVE("NATIVE", true),
    OOM("OOM", true),
    NON_FATAL("NON-FATAL", false),
}

/** Filter pills shown on the BuildConsole Crashes tab. */
enum class CrashFilter(val label: String) {
    All("All"),
    Launch("Launch"),
    Crash("Crash"),
    AnrNative("ANR / Native"),
    NonFatal("Non-Fatal");

    fun matches(c: AppCrashUi): Boolean = when (this) {
        All -> true
        Launch -> c.isLaunchCrash || c.kind == AppCrashKindUi.LAUNCH_CRASH
        Crash -> c.kind == AppCrashKindUi.CRASH || c.kind == AppCrashKindUi.LAUNCH_CRASH
        AnrNative -> c.kind == AppCrashKindUi.ANR || c.kind == AppCrashKindUi.NATIVE || c.kind == AppCrashKindUi.OOM
        NonFatal -> c.kind == AppCrashKindUi.NON_FATAL
    }
}

data class CrashStackFrameUi(
    val raw: String,
    val className: String? = null,
    val methodName: String? = null,
    val fileName: String? = null,
    val lineNumber: Int = 0,
    val isProjectHint: Boolean = false,
)

data class AppCrashUi(
    val id: String,
    val kind: AppCrashKindUi,
    val timestampMs: Long,
    val timeLabel: String = "",
    val packageName: String = "",
    val pid: Int = 0,
    val thread: String = "",
    val isLaunchCrash: Boolean = false,
    val activity: String = "",
    val exceptionClass: String = "",
    val message: String = "",
    val stackTrace: String = "",
    val frames: List<CrashStackFrameUi> = emptyList(),
    val topProjectFrame: CrashStackFrameUi? = null,
    val breadcrumbs: List<String> = emptyList(),
    val sdkInt: Int = 0,
    val device: String = "",
    val fromExitInfo: Boolean = false,
) {
    val shortExceptionName: String
        get() = exceptionClass.substringAfterLast('.').ifBlank { kind.label }

    val shortLocation: String?
        get() = topProjectFrame?.let { f ->
            val file = f.fileName ?: return@let null
            if (f.lineNumber > 0) "$file:${f.lineNumber}" else file
        }
}

data class AppCrashState(
    val crashes: List<AppCrashUi> = emptyList(),
    val unreadCount: Int = 0,
    val bannerCrash: AppCrashUi? = null,
)

fun filterCrashes(crashes: List<AppCrashUi>, filter: CrashFilter): List<AppCrashUi> =
    if (filter == CrashFilter.All) crashes else crashes.filter { filter.matches(it) }

fun formatCrashReport(c: AppCrashUi): String = buildString {
    append('[').append(c.kind.label).append("] ")
    append(c.exceptionClass.ifBlank { c.kind.label })
    if (c.message.isNotBlank()) append(": ").append(c.message)
    append('\n')
    val meta = buildList {
        if (c.timeLabel.isNotBlank()) add(c.timeLabel)
        if (c.packageName.isNotBlank()) add(c.packageName)
        if (c.activity.isNotBlank()) add("activity=${c.activity.substringAfterLast('.')}")
        if (c.thread.isNotBlank()) add("thread=${c.thread}")
        if (c.pid > 0) add("pid=${c.pid}")
        if (c.device.isNotBlank()) add(c.device)
        if (c.sdkInt > 0) add("API ${c.sdkInt}")
        if (c.fromExitInfo) add("source=ExitInfo")
    }
    if (meta.isNotEmpty()) append(meta.joinToString(" • ")).append('\n')
    if (c.stackTrace.isNotBlank()) {
        append('\n').append(c.stackTrace.trimEnd()).append('\n')
    }
    if (c.breadcrumbs.isNotEmpty()) {
        append("\n--- Breadcrumbs (last ${c.breadcrumbs.size}) ---\n")
        c.breadcrumbs.forEach { append(it).append('\n') }
    }
}.trimEnd()

fun formatAllCrashesReport(crashes: List<AppCrashUi>): String =
    crashes.joinToString("\n\n========================================\n\n", transform = ::formatCrashReport)

fun formatCrashAiPrompt(c: AppCrashUi): String = buildString {
    append("Please diagnose and fix this Android ")
    append(if (c.isLaunchCrash) "launch crash" else c.kind.label.lowercase())
    append(" captured without ADB:\n\n")
    append(formatCrashReport(c))
    c.shortLocation?.let { loc ->
        append("\n\nTop project location: ").append(loc)
    }
    append("\n\nIdentify the root cause, explain it briefly, and propose the minimal safe fix.")
}

/**
 * Multiplatform host bridge exposing persisted Zero-ADB crashes / ANRs / ExitInfo events / grouped non-fatals
 * captured by `:applog-runtime`. Kept separate from `IdeBackend` so `RemoteIdeBackend` stays untouched.
 */
interface AppCrashBridge {
    val supported: Boolean
    val state: StateFlow<AppCrashState>
    /** Monotonic token bumped when an external deep-link asks to open the Crashes tab immediately. */
    val openTabToken: StateFlow<Long> get() = DEFAULT_TOKEN

    fun start() {}
    fun stop() {}
    fun markAllSeen() {}
    fun dismissBanner() {}
    fun clearCrashes() {}
    fun resolveSourcePath(className: String?, fileName: String?): String? = null

    object Unsupported : AppCrashBridge {
        override val supported: Boolean = false
        override val state: StateFlow<AppCrashState> = MutableStateFlow(AppCrashState())
    }

    companion object {
        private val DEFAULT_TOKEN: StateFlow<Long> = MutableStateFlow(0L)
    }
}

val LocalAppCrashBridge = staticCompositionLocalOf<AppCrashBridge> { AppCrashBridge.Unsupported }
