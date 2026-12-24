package dev.ide.android.crash

import dev.ide.android.AppLogSinkRegistry
import dev.ide.core.applog.AppCrashKind
import dev.ide.core.applog.AppCrashRecord
import dev.ide.core.applog.CrashStackFrame
import dev.ide.core.applog.CrashStackParser
import dev.ide.ui.backend.AppCrashBridge
import dev.ide.ui.backend.AppCrashKindUi
import dev.ide.ui.backend.AppCrashState
import dev.ide.ui.backend.AppCrashUi
import dev.ide.ui.backend.CrashStackFrameUi
import dev.ide.ui.backend.IdeBackend
import java.io.File
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.concurrent.ConcurrentHashMap
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch

/**
 * Android host [AppCrashBridge] wired directly to [AppLogSinkRegistry.crashesFlow].
 * Tracks unseen crashes, raises the live alert banner for newly arriving or recent fatal crashes, and resolves
 * stack-trace frames to real source files inside the currently open project.
 */
class AndroidAppCrashBridge(
    private val backend: IdeBackend?,
) : AppCrashBridge {

    override val supported: Boolean = true

    private val _state = MutableStateFlow(AppCrashState())
    override val state: StateFlow<AppCrashState> get() = _state
    override val openTabToken: StateFlow<Long> get() = AppLogSinkRegistry.openCrashesTabToken

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private var collectJob: Job? = null

    private val lock = Any()
    private val seenIds = LinkedHashSet<String>()
    private var initialized = false
    private var dismissedBannerId: String? = null
    private var cachedRoot: String? = null
    private val fileCache = ConcurrentHashMap<String, String>()

    override fun start() {
        if (collectJob != null) return
        collectJob = scope.launch {
            AppLogSinkRegistry.crashesFlow.collect { records ->
                publish(records)
            }
        }
    }

    override fun stop() {
        collectJob?.cancel()
        collectJob = null
    }

    override fun markAllSeen() {
        synchronized(lock) {
            val current = _state.value.crashes
            current.forEach { seenIds.add(it.id) }
            current.firstOrNull()?.id?.let { dismissedBannerId = it }
            _state.value = _state.value.copy(unreadCount = 0, bannerCrash = null)
        }
    }

    override fun dismissBanner() {
        synchronized(lock) {
            dismissedBannerId = _state.value.bannerCrash?.id ?: dismissedBannerId
            _state.value = _state.value.copy(bannerCrash = null)
        }
    }

    override fun clearCrashes() {
        synchronized(lock) {
            seenIds.clear()
            dismissedBannerId = null
        }
        AppLogSinkRegistry.active?.clearCrashes()
        _state.value = AppCrashState()
    }

    override fun resolveSourcePath(className: String?, fileName: String?): String? {
        val targetFile = fileName?.trim()?.takeIf { it.isNotEmpty() } ?: return null
        val root = backend?.project?.rootPath?.takeIf { it.isNotBlank() } ?: return null
        if (root != cachedRoot) {
            cachedRoot = root
            fileCache.clear()
        }
        val cacheKey = "${className.orEmpty()}|$targetFile"
        fileCache[cacheKey]?.let { return it.takeIf { p -> p.isNotEmpty() } }

        val pkgPath = className
            ?.substringBefore('$')
            ?.substringBeforeLast('.', "")
            ?.replace('.', '/')
            ?.takeIf { it.isNotEmpty() }
        val exactSuffix = pkgPath?.let { "/$it/$targetFile" }
        val fileSuffix = "/$targetFile"

        val found = findProjectFile(File(root), exactSuffix, fileSuffix)
        fileCache[cacheKey] = found.orEmpty()
        return found
    }

    private fun publish(records: List<AppCrashRecord>) {
        val mapped = records.map { it.toUi() }
        synchronized(lock) {
            val now = System.currentTimeMillis()
            val prevBanner = _state.value.bannerCrash
            val newBanner: AppCrashUi?

            if (!initialized) {
                initialized = true
                // On initial load, surface a banner only if the newest fatal crash happened very recently.
                val latest = mapped.firstOrNull { it.kind.isFatal }
                newBanner = latest?.takeIf {
                    it.id != dismissedBannerId && it.timestampMs > 0L && (now - it.timestampMs) <= RECENT_BANNER_MS
                }
            } else {
                val newestUnseenFatal = mapped.firstOrNull { it.kind.isFatal && it.id !in seenIds && it.id != dismissedBannerId }
                newBanner = newestUnseenFatal ?: prevBanner?.takeIf { prev ->
                    prev.id != dismissedBannerId && mapped.any { it.id == prev.id }
                }
            }

            val unread = mapped.count { it.id !in seenIds }
            _state.value = AppCrashState(
                crashes = mapped,
                unreadCount = unread,
                bannerCrash = newBanner,
            )
        }
    }

    private fun AppCrashRecord.toUi(): AppCrashUi {
        val parsedFrames = CrashStackParser.parseFrames(stackTrace, packageName).map { it.toUi() }
        val topFrame = CrashStackParser.topProjectFrame(stackTrace, packageName)?.toUi()
        return AppCrashUi(
            id = id,
            kind = when (kind) {
                AppCrashKind.LAUNCH_CRASH -> AppCrashKindUi.LAUNCH_CRASH
                AppCrashKind.CRASH -> AppCrashKindUi.CRASH
                AppCrashKind.ANR -> AppCrashKindUi.ANR
                AppCrashKind.NATIVE -> AppCrashKindUi.NATIVE
                AppCrashKind.OOM -> AppCrashKindUi.OOM
                AppCrashKind.NON_FATAL -> AppCrashKindUi.NON_FATAL
            },
            timestampMs = timestampMs,
            timeLabel = formatTime(timestampMs),
            packageName = packageName,
            pid = pid,
            thread = thread,
            isLaunchCrash = isLaunchCrash,
            activity = activity,
            exceptionClass = exceptionClass,
            message = message,
            stackTrace = stackTrace,
            frames = parsedFrames,
            topProjectFrame = topFrame,
            breadcrumbs = breadcrumbs,
            sdkInt = sdkInt,
            device = device,
            fromExitInfo = fromExitInfo,
        )
    }

    private fun CrashStackFrame.toUi(): CrashStackFrameUi = CrashStackFrameUi(
        raw = raw,
        className = className,
        methodName = methodName,
        fileName = fileName,
        lineNumber = lineNumber,
        isProjectHint = isProjectHint,
    )

    private fun findProjectFile(root: File, exactSuffix: String?, fileSuffix: String): String? {
        if (!root.isDirectory) return null
        val stack = ArrayDeque<File>()
        stack.addLast(root)
        var visited = 0
        var fallbackMatch: String? = null
        while (stack.isNotEmpty() && visited < MAX_SCAN_FILES) {
            val dir = stack.removeLast()
            val children = dir.listFiles() ?: continue
            for (child in children) {
                visited++
                val name = child.name
                if (child.isDirectory) {
                    if (name in SKIP_DIRS) continue
                    stack.addLast(child)
                } else {
                    val normalized = child.absolutePath.replace('\\', '/')
                    if (exactSuffix != null && normalized.endsWith(exactSuffix)) {
                        return child.absolutePath
                    }
                    if (fallbackMatch == null && normalized.endsWith(fileSuffix)) {
                        fallbackMatch = child.absolutePath
                    }
                }
            }
        }
        return fallbackMatch
    }

    private fun formatTime(ms: Long): String {
        if (ms <= 0L) return ""
        return runCatching {
            Instant.ofEpochMilli(ms).atZone(ZoneId.systemDefault()).toLocalTime().format(TIME_FORMAT)
        }.getOrDefault("")
    }

    companion object {
        private const val RECENT_BANNER_MS = 10 * 60 * 1000L
        private const val MAX_SCAN_FILES = 5_000
        private val SKIP_DIRS = setOf("build", ".gradle", ".git", "node_modules", ".idea", ".codeassist", "caches")
        private val TIME_FORMAT = DateTimeFormatter.ofPattern("HH:mm:ss")
    }
}
