package dev.ide.android.debug

import dev.ide.android.AppLogSinkRegistry
import dev.ide.android.adb.AndroidAdbBridge
import dev.ide.core.adb.AdbDeviceOps
import dev.ide.core.debug.JdwpListener
import dev.ide.core.debug.JdwpPauseEvent
import dev.ide.core.debug.JdwpProtocol
import dev.ide.core.debug.JdwpSession
import dev.ide.core.debug.JdwpStackFrame
import dev.ide.core.debug.JdwpVariable
import dev.ide.ui.backend.DebugBridge
import dev.ide.ui.backend.DebugSessionStatus
import dev.ide.ui.backend.DebugStackFrame
import dev.ide.ui.backend.DebugVariableNode
import dev.ide.ui.backend.DebugWatchEntry
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.withContext
import java.io.File
import java.util.concurrent.ConcurrentHashMap

/**
 * Android host [DebugBridge] attaching to the target debug APK's ART VM over Wireless ADB (`jdwp:<pid>`).
 * Supports `am start -D` waiting-for-debugger launch as well as hot-attaching to any running debug process.
 */
class AndroidDebugBridge(
    private val adbBridge: AndroidAdbBridge,
) : DebugBridge.LocalOnly(supported = true) {

    @Volatile private var session: JdwpSession? = null
    @Volatile private var softDebugActive: Boolean = false
    @Volatile private var softPollThread: Thread? = null
    @Volatile private var softPausedKey: String = ""
    @Volatile private var inspectorIsBound: () -> Boolean = { false }
    @Volatile private var inspectorPkg: () -> String = { "" }
    @Volatile private var inspectorTransact: ((Int, String) -> String?)? = null
    @Volatile private var projectRootPath: String? = null
    @Volatile private var defaultTargetPackage: String? = null
    @Volatile private var cachedFrames: List<JdwpStackFrame> = emptyList()
    @Volatile private var cachedPausedThreadId: Long = 0L
    private val sourceFileCache = ConcurrentHashMap<String, List<String>>()

    /** Wire the optional `:applog-runtime` Binder agent for zero-ADB soft-debug checkpoint fallback. */
    fun bindInspectorAgent(
        isBound: () -> Boolean,
        packageName: () -> String,
        transact: (cmd: Int, argJson: String) -> String?,
    ) {
        inspectorIsBound = isBound
        inspectorPkg = packageName
        inspectorTransact = transact
    }

    override fun setProjectContext(rootPath: String?, defaultPackage: String?) {
        if (projectRootPath != rootPath) {
            projectRootPath = rootPath
            sourceFileCache.clear()
        }
        if (!defaultPackage.isNullOrBlank()) {
            defaultTargetPackage = defaultPackage
        }
    }

    override fun toggleBreakpoint(filePath: String, lineOneBased: Int) {
        super.toggleBreakpoint(filePath, lineOneBased)
        val live = session
        if (live != null) {
            val enabledNow = _state.value.breakpoints.any { it.filePath == filePath && it.lineOneBased == lineOneBased && it.enabled }
            Thread {
                runCatching {
                    if (enabledNow) live.setBreakpoint(filePath, lineOneBased)
                    else live.removeBreakpoint(filePath, lineOneBased)
                }
            }.apply { isDaemon = true; start() }
        } else if (softDebugActive) {
            Thread { runCatching { syncSoftBreakpoints() } }.apply { isDaemon = true; start() }
        }
    }

    override fun setBreakpointEnabled(filePath: String, lineOneBased: Int, enabled: Boolean) {
        super.setBreakpointEnabled(filePath, lineOneBased, enabled)
        val live = session
        if (live != null) {
            Thread {
                runCatching {
                    if (enabled) live.setBreakpoint(filePath, lineOneBased)
                    else live.removeBreakpoint(filePath, lineOneBased)
                }
            }.apply { isDaemon = true; start() }
        } else if (softDebugActive) {
            Thread { runCatching { syncSoftBreakpoints() } }.apply { isDaemon = true; start() }
        }
    }

    override fun removeBreakpoint(filePath: String, lineOneBased: Int) {
        super.removeBreakpoint(filePath, lineOneBased)
        val live = session
        if (live != null) {
            Thread { runCatching { live.removeBreakpoint(filePath, lineOneBased) } }.apply { isDaemon = true; start() }
        } else if (softDebugActive) {
            Thread { runCatching { syncSoftBreakpoints() } }.apply { isDaemon = true; start() }
        }
    }

    override suspend fun attachToRunningApp(packageName: String?) = withContext(Dispatchers.IO) {
        val pkg = resolveTargetPackage(packageName)
        val client = adbBridge.ensureAdbClient()
        if (client == null) {
            if (inspectorIsBound() && inspectorTransact != null) {
                attachSoftDebug(pkg ?: inspectorPkg().ifBlank { "debug-app" })
                return@withContext
            }
            _state.update {
                it.copy(errorMessage = "Connect Wireless ADB first, or open a debug app with IdeSoftDebug hooks.")
            }
            return@withContext
        }
        if (pkg.isNullOrBlank()) {
            _state.update { it.copy(errorMessage = "Enter target package name (or launch debug app first).") }
            return@withContext
        }
        detach()
        _state.update { it.copy(status = DebugSessionStatus.WAITING_FOR_DEBUGGER, targetPackage = pkg, errorMessage = null) }
        appendConsole("Finding running PID for $pkg…")
        val pid = client.execShell("pidof -s ${AdbDeviceOps.shellQuote(pkg)}").trim().toIntOrNull()
        if (pid == null || pid <= 0) {
            _state.update {
                it.copy(
                    status = DebugSessionStatus.DISCONNECTED,
                    errorMessage = "App '$pkg' is not running. Use 'Debug Launch' to start it.",
                )
            }
            return@withContext
        }
        val debuggablePids = runCatching { client.queryJdwpPids() }.getOrDefault(emptyList())
        if (debuggablePids.isNotEmpty() && pid !in debuggablePids) {
            _state.update {
                it.copy(
                    status = DebugSessionStatus.DISCONNECTED,
                    errorMessage = "PID $pid is not debuggable (build Debug variant, not Release).",
                )
            }
            return@withContext
        }
        attachPidInternal(client, pkg, pid, resumeAfterSync = false)
    }

    override suspend fun launchAndDebugApp(packageName: String?) = withContext(Dispatchers.IO) {
        val pkg = resolveTargetPackage(packageName)
        if (pkg.isNullOrBlank()) {
            _state.update { it.copy(errorMessage = "Enter target package name to launch debugger.") }
            return@withContext
        }
        val client = adbBridge.ensureAdbClient()
        if (client == null) {
            _state.update { it.copy(errorMessage = "Connect Wireless ADB first (More → Wireless ADB & Shell).") }
            return@withContext
        }
        detach()
        _state.update { it.copy(status = DebugSessionStatus.WAITING_FOR_DEBUGGER, targetPackage = pkg, errorMessage = null) }
        appendConsole("Launching $pkg with Waiting-For-Debugger (`am start -D`)…")

        runCatching { client.execShell("am force-stop ${AdbDeviceOps.shellQuote(pkg)}") }
        val resolved = client.execShell("cmd package resolve-activity --brief ${AdbDeviceOps.shellQuote(pkg)}")
            .lines().map { it.trim() }.lastOrNull { '/' in it && !it.startsWith("priority") }
        val startOut = if (!resolved.isNullOrBlank()) {
            client.execShell("am start -D -W -n ${AdbDeviceOps.shellQuote(resolved)}")
        } else {
            client.execShell("am start -D -a android.intent.action.MAIN -c android.intent.category.LAUNCHER ${AdbDeviceOps.shellQuote(pkg)}")
        }
        if ("Error:" in startOut && "Starting:" !in startOut) {
            _state.update {
                it.copy(
                    status = DebugSessionStatus.DISCONNECTED,
                    errorMessage = startOut.trim().take(220),
                )
            }
            return@withContext
        }

        var pid: Int? = null
        repeat(20) {
            val found = runCatching { client.execShell("pidof -s ${AdbDeviceOps.shellQuote(pkg)}").trim().toIntOrNull() }.getOrNull()
            if (found != null && found > 0) {
                val jdwpList = runCatching { client.queryJdwpPids() }.getOrDefault(emptyList())
                if (jdwpList.isEmpty() || found in jdwpList) {
                    pid = found
                    return@repeat
                }
            }
            delay(250)
        }
        val targetPid = pid
        if (targetPid == null) {
            _state.update {
                it.copy(
                    status = DebugSessionStatus.DISCONNECTED,
                    errorMessage = "Timed out waiting for debuggable PID of $pkg.",
                )
            }
            return@withContext
        }
        attachPidInternal(client, pkg, targetPid, resumeAfterSync = true)
    }

    private fun attachPidInternal(
        client: dev.ide.core.adb.AdbClient,
        pkg: String,
        pid: Int,
        resumeAfterSync: Boolean,
    ) {
        try {
            val (inp, out) = client.openStreamAsStreams("jdwp:$pid", timeoutMs = 8_000)
            val jdwp = JdwpSession.attach(
                input = inp,
                output = out,
                listener = object : JdwpListener {
                    override fun onPaused(event: JdwpPauseEvent) = handlePaused(event)
                    override fun onResumed() {
                        cachedFrames = emptyList()
                        _state.update {
                            it.copy(
                                status = DebugSessionStatus.RUNNING,
                                suspendedThreadName = "",
                                pauseReason = "",
                                activeFilePath = null,
                                activeLineOneBased = -1,
                                frames = emptyList(),
                                variables = emptyList(),
                            )
                        }
                    }

                    override fun onDisconnected(reason: String) {
                        session = null
                        cachedFrames = emptyList()
                        _state.update {
                            it.copy(
                                status = DebugSessionStatus.DISCONNECTED,
                                pid = null,
                                suspendedThreadName = "",
                                pauseReason = "",
                                activeFilePath = null,
                                activeLineOneBased = -1,
                                frames = emptyList(),
                                variables = emptyList(),
                            )
                        }
                        appendConsole("Disconnected: $reason")
                    }

                    override fun onLog(message: String) = appendConsole(message)
                },
                onClose = {
                    runCatching { inp.close() }
                    runCatching { out.close() }
                },
            )
            session = jdwp
            val activeBps = _state.value.breakpoints.filter { it.enabled }.map { it.filePath to it.lineOneBased }
            jdwp.syncBreakpoints(activeBps)
            if (resumeAfterSync) jdwp.resume()
            _state.update {
                it.copy(
                    status = DebugSessionStatus.RUNNING,
                    targetPackage = pkg,
                    pid = pid,
                    vmName = jdwp.vmDescription,
                    errorMessage = null,
                )
            }
            appendConsole("JDWP attached to $pkg (pid $pid) • ${activeBps.size} breakpoints synced")
        } catch (e: Exception) {
            _state.update {
                it.copy(
                    status = DebugSessionStatus.DISCONNECTED,
                    pid = null,
                    errorMessage = e.message ?: "Failed attaching JDWP to pid $pid",
                )
            }
            appendConsole("JDWP attach error: ${e.message}")
        }
    }

    private fun handlePaused(event: JdwpPauseEvent) {
        val jdwp = session ?: return
        cachedPausedThreadId = event.threadId
        cachedFrames = event.frames
        val uiFrames = event.frames.map { f ->
            val resolvedPath = findSourceFilePath(f.sourceFile, f.className)
            DebugStackFrame(
                frameId = f.frameId,
                threadId = f.threadId,
                className = f.className,
                methodName = f.methodName,
                sourceFile = f.sourceFile,
                filePath = resolvedPath,
                lineOneBased = f.lineOneBased,
            )
        }
        val topFrame = event.frames.firstOrNull()
        val topUi = uiFrames.firstOrNull()
        val uiVars = if (topFrame != null) jdwp.getFrameVariables(topFrame).map(::toUiVar) else emptyList()
        val updatedWatches = if (topFrame != null) {
            _state.value.watches.map { w ->
                val (v, t) = runCatching { jdwp.evaluateWatch(topFrame, w.expression) }.getOrDefault("<error>" to "?")
                w.copy(value = v, typeName = t)
            }
        } else {
            _state.value.watches
        }
        val reason = when (event.eventKind) {
            JdwpProtocol.EK_BREAKPOINT -> "breakpoint"
            JdwpProtocol.EK_SINGLE_STEP -> "step"
            JdwpProtocol.EK_EXCEPTION -> "exception"
            else -> "suspended"
        }
        _state.update {
            it.copy(
                status = DebugSessionStatus.PAUSED,
                suspendedThreadName = event.threadName,
                pauseReason = reason,
                activeFilePath = topUi?.filePath,
                activeLineOneBased = topUi?.lineOneBased ?: -1,
                selectedFrameId = topUi?.frameId,
                frames = uiFrames,
                variables = uiVars,
                watches = updatedWatches,
                errorMessage = null,
            )
        }
        appendConsole("Paused ($reason) on [${event.threadName}] at ${topUi?.sourceFile ?: "?"}:${topUi?.lineOneBased ?: -1}")
    }

    override suspend fun selectStackFrame(frame: DebugStackFrame) = withContext(Dispatchers.IO) {
        val jdwp = session ?: return@withContext
        val rawFrame = cachedFrames.firstOrNull { it.frameId == frame.frameId } ?: return@withContext
        val vars = runCatching { jdwp.getFrameVariables(rawFrame).map(::toUiVar) }.getOrDefault(emptyList())
        val updatedWatches = _state.value.watches.map { w ->
            val (v, t) = runCatching { jdwp.evaluateWatch(rawFrame, w.expression) }.getOrDefault("<error>" to "?")
            w.copy(value = v, typeName = t)
        }
        _state.update {
            it.copy(
                selectedFrameId = frame.frameId,
                activeFilePath = frame.filePath,
                activeLineOneBased = frame.lineOneBased,
                variables = vars,
                watches = updatedWatches,
            )
        }
    }

    override suspend fun loadObjectChildren(variable: DebugVariableNode): List<DebugVariableNode> = withContext(Dispatchers.IO) {
        val jdwp = session ?: return@withContext emptyList()
        if (!variable.expandable || variable.objectId == 0L) return@withContext emptyList()
        runCatching { jdwp.inspectObjectChildren(variable.objectId, variable.tag, variable.id).map(::toUiVar) }
            .getOrDefault(emptyList())
    }

    override suspend fun addWatch(expression: String) = withContext(Dispatchers.IO) {
        val expr = expression.trim()
        if (expr.isEmpty()) return@withContext
        val jdwp = session
        val frame = cachedFrames.firstOrNull { it.frameId == _state.value.selectedFrameId } ?: cachedFrames.firstOrNull()
        val entry = if (jdwp != null && frame != null) {
            val (v, t) = runCatching { jdwp.evaluateWatch(frame, expr) }.getOrDefault("<error>" to "?")
            DebugWatchEntry(expr, v, t)
        } else {
            DebugWatchEntry(expr, "<waiting for pause>")
        }
        _state.update { s ->
            val rest = s.watches.filterNot { it.expression == expr }
            s.copy(watches = rest + entry)
        }
    }

    override suspend fun stepOver() = withContext(Dispatchers.IO) {
        if (softDebugActive) {
            softPausedKey = ""
            inspectorTransact?.invoke(dev.ide.core.inspector.InspectorWire.CMD_SOFT_DEBUG_RESUME, """{"step":"true"}""")
            _state.update { it.copy(status = DebugSessionStatus.RUNNING) }
            return@withContext
        }
        val jdwp = session ?: return@withContext
        val tid = cachedPausedThreadId.takeIf { it != 0L } ?: return@withContext
        runCatching { jdwp.step(tid, JdwpProtocol.STEP_OVER) }
            .onFailure { e -> _state.update { s -> s.copy(errorMessage = e.message) } }
    }

    override suspend fun stepInto() = withContext(Dispatchers.IO) {
        val jdwp = session ?: return@withContext
        val tid = cachedPausedThreadId.takeIf { it != 0L } ?: return@withContext
        runCatching { jdwp.step(tid, JdwpProtocol.STEP_INTO) }
            .onFailure { e -> _state.update { s -> s.copy(errorMessage = e.message) } }
    }

    override suspend fun stepOut() = withContext(Dispatchers.IO) {
        val jdwp = session ?: return@withContext
        val tid = cachedPausedThreadId.takeIf { it != 0L } ?: return@withContext
        runCatching { jdwp.step(tid, JdwpProtocol.STEP_OUT) }
            .onFailure { e -> _state.update { s -> s.copy(errorMessage = e.message) } }
    }

    override suspend fun resume() {
        withContext(Dispatchers.IO) {
            if (softDebugActive) {
                softPausedKey = ""
                inspectorTransact?.invoke(dev.ide.core.inspector.InspectorWire.CMD_SOFT_DEBUG_RESUME, """{"step":"false"}""")
                _state.update { it.copy(status = DebugSessionStatus.RUNNING) }
            } else {
                session?.resume()
            }
        }
    }

    override suspend fun pause() = withContext(Dispatchers.IO) {
        val jdwp = session ?: return@withContext
        runCatching { jdwp.suspendVm() }
            .onFailure { e -> _state.update { s -> s.copy(errorMessage = e.message) } }
    }

    override fun detach() {
        val wasSoft = softDebugActive
        softDebugActive = false
        softPausedKey = ""
        softPollThread?.interrupt()
        softPollThread = null
        if (wasSoft) {
            Thread {
                runCatching {
                    inspectorTransact?.invoke(
                        dev.ide.core.inspector.InspectorWire.CMD_SOFT_DEBUG_SET_BREAKPOINTS,
                        """{"enabled":"false","breakpoints":""}""",
                    )
                }
            }.apply { isDaemon = true; start() }
        }
        val cur = session
        session = null
        cachedFrames = emptyList()
        cachedPausedThreadId = 0L
        if (cur != null) {
            Thread { runCatching { cur.close() } }.apply { isDaemon = true; start() }
        }
        super.detach()
    }

    private fun attachSoftDebug(pkg: String) {
        detach()
        softDebugActive = true
        syncSoftBreakpoints()
        val bpCount = _state.value.breakpoints.count { it.enabled }
        _state.update {
            it.copy(
                status = DebugSessionStatus.RUNNING,
                targetPackage = pkg,
                vmName = "Binder Soft-Debug (No-ADB)",
                errorMessage = null,
            )
        }
        appendConsole("Soft-Debug attached to $pkg over Binder (no ADB) • $bpCount breakpoint(s) synced.")
        softPollThread = Thread {
            while (softDebugActive) {
                if (!inspectorIsBound()) {
                    _state.update { it.copy(status = DebugSessionStatus.DISCONNECTED, errorMessage = "Debug app disconnected.") }
                    softDebugActive = false
                    break
                }
                val raw = runCatching {
                    inspectorTransact?.invoke(dev.ide.core.inspector.InspectorWire.CMD_SOFT_DEBUG_GET_STATE, "{}")
                }.getOrNull()
                if (raw != null) {
                    val sd = dev.ide.core.inspector.InspectorWire.parseSoftDebugState(raw)
                    if (sd.paused) {
                        val key = "${sd.file}:${sd.line}:${sd.thread}"
                        if (key != softPausedKey) {
                            softPausedKey = key
                            val uiFrames = sd.frames.mapIndexed { idx, line ->
                                val loc = line.substringAfterLast('(', "").substringBefore(')', "")
                                val src = loc.substringBefore(':')
                                val ln = loc.substringAfter(':', "-1").toIntOrNull() ?: -1
                                val fq = line.substringBefore('(')
                                val cls = fq.substringBeforeLast('.', fq)
                                val mth = fq.substringAfterLast('.', fq)
                                DebugStackFrame(
                                    frameId = idx.toLong() + 1L,
                                    threadId = 1L,
                                    className = cls,
                                    methodName = mth,
                                    sourceFile = src,
                                    filePath = findSourceFilePath(src, cls),
                                    lineOneBased = ln,
                                )
                            }
                            val vars = sd.locals.entries.mapIndexed { idx, (k, v) ->
                                DebugVariableNode(
                                    id = "sd-$idx-$k",
                                    name = k,
                                    typeName = "value",
                                    value = v,
                                    expandable = false,
                                )
                            }
                            val resolvedTop = findSourceFilePath(sd.file.substringAfterLast('/'), "")
                            _state.update {
                                it.copy(
                                    status = DebugSessionStatus.PAUSED,
                                    suspendedThreadName = sd.thread,
                                    pauseReason = "soft-breakpoint",
                                    activeFilePath = resolvedTop ?: uiFrames.firstOrNull()?.filePath,
                                    activeLineOneBased = sd.line,
                                    selectedFrameId = uiFrames.firstOrNull()?.frameId,
                                    frames = uiFrames,
                                    variables = vars,
                                    errorMessage = null,
                                )
                            }
                            appendConsole("Soft-Debug paused on [${sd.thread}] at ${sd.file}:${sd.line}")
                        }
                    } else if (_state.value.status == DebugSessionStatus.PAUSED) {
                        softPausedKey = ""
                        _state.update { it.copy(status = DebugSessionStatus.RUNNING) }
                    }
                }
                try {
                    Thread.sleep(350L)
                } catch (_: InterruptedException) {
                    break
                }
            }
        }.apply { isDaemon = true; name = "soft-debug-poll"; start() }
    }

    private fun syncSoftBreakpoints() {
        val list = _state.value.breakpoints
            .filter { it.enabled }
            .joinToString(",") { "${it.filePath.substringAfterLast('/').substringAfterLast('\\')}:${it.lineOneBased}" }
        val payload = org.json.JSONObject()
            .put("enabled", if (list.isEmpty()) "false" else "true")
            .put("breakpoints", list)
            .toString()
        inspectorTransact?.invoke(dev.ide.core.inspector.InspectorWire.CMD_SOFT_DEBUG_SET_BREAKPOINTS, payload)
    }

    private fun resolveTargetPackage(explicit: String?): String? {
        val trimmed = explicit?.trim()?.takeIf { it.isNotEmpty() }
        if (trimmed != null) return trimmed
        val watched = AppLogSinkRegistry.active?.acceptedPackages()?.firstOrNull()
        if (!watched.isNullOrBlank()) return watched
        return defaultTargetPackage
    }

    private fun findSourceFilePath(sourceFile: String, className: String): String? {
        val root = projectRootPath ?: return null
        if (sourceFile.isBlank()) return null
        val rootDir = File(root)
        if (!rootDir.isDirectory) return null
        val candidates = sourceFileCache.getOrPut(sourceFile) {
            rootDir.walkTopDown()
                .maxDepth(12)
                .filter { it.isFile && it.name.equals(sourceFile, ignoreCase = true) }
                .map { it.absolutePath }
                .toList()
        }
        if (candidates.size == 1) return candidates.first()
        val pkgDir = className.substringBeforeLast('.', "").replace('.', '/')
        return candidates.firstOrNull { pkgDir.isNotEmpty() && "/$pkgDir/" in it.replace('\\', '/') }
            ?: candidates.firstOrNull()
    }

    private fun toUiVar(v: JdwpVariable) = DebugVariableNode(
        id = v.id,
        name = v.name,
        typeName = v.typeName,
        value = v.value,
        expandable = v.expandable,
        objectId = v.objectId,
        tag = v.tag,
    )

    private fun appendConsole(line: String) {
        _state.update { s ->
            val next = (s.consoleLines + line).takeLast(120)
            s.copy(consoleLines = next)
        }
    }
}
