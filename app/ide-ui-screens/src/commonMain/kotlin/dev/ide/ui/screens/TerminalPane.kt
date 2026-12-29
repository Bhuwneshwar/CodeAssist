package dev.ide.ui.screens

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.style.TextDecoration
import androidx.compose.ui.unit.dp
import dev.ide.ui.LocalTerminalOpener
import dev.ide.ui.LocalWirelessAdbOpener
import dev.ide.ui.LtrContent
import dev.ide.ui.backend.AdbConnectionStatus
import dev.ide.ui.backend.AdbStreamSession
import dev.ide.ui.backend.AnsiStyle
import dev.ide.ui.backend.IdeBackend
import dev.ide.ui.backend.LocalDeviceAdbBridge
import dev.ide.ui.backend.LocalHybridGradleBridge
import dev.ide.ui.components.Chip
import dev.ide.ui.components.IconButtonCa
import dev.ide.ui.ext.ToolWindowAnchor
import dev.ide.ui.ext.ToolWindowContribution
import dev.ide.ui.ext.UiContributionScope
import dev.ide.ui.ext.UiPlugin
import dev.ide.ui.icons.CaIcons
import dev.ide.ui.theme.Ca
import dev.ide.ui.theme.Ide
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/**
 * Contributes the bottom **Terminal** tab inside [dev.ide.ui.components.BuildConsole] so the user can open an
 * interactive Wireless ADB or local shell directly beside Problems, Log, Steps, and Logcat.
 */
object TerminalUiPlugin : UiPlugin {
    override val id: String = "ide-terminal"

    override fun contributeUi(scope: UiContributionScope) {
        scope.toolWindow(
            ToolWindowContribution(
                id = "adb.terminal",
                title = "Terminal",
                iconId = "terminal",
                anchor = ToolWindowAnchor.BOTTOM,
                order = 500,
                content = { ctx ->
                    val openAdb = LocalWirelessAdbOpener.current
                    TerminalPane(
                        backend = ctx.backend,
                        onOpenWirelessAdb = openAdb,
                        modifier = Modifier.fillMaxSize().padding(horizontal = 10.dp, vertical = 6.dp),
                    )
                },
            ),
        )
    }
}

private const val MAX_TERMINAL_LINES = 600

private enum class TerminalMode { Adb, Local, Ubuntu }

/**
 * Interactive ANSI-stripped shell console supporting both Wireless ADB PTY (`shell:`) and local POSIX shell
 * (`/system/bin/sh`), with command history, quick control keys (`Ctrl+C`, `Tab`), Clear, and Copy.
 */
@Composable
fun TerminalPane(
    backend: IdeBackend?,
    onOpenWirelessAdb: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val bridge = LocalDeviceAdbBridge.current
    val hybridBridge = LocalHybridGradleBridge.current
    val openTerminalFull = LocalTerminalOpener.current
    val adbState by bridge.state.collectAsState()
    val hybridState by hybridBridge.state.collectAsState()
    val adbConnected = adbState.status == AdbConnectionStatus.CONNECTED

    var mode by remember(adbConnected, bridge.localShellSupported) {
        mutableStateOf(
            when {
                adbConnected -> TerminalMode.Adb
                bridge.localShellSupported -> TerminalMode.Local
                else -> TerminalMode.Adb
            },
        )
    }
    var session by remember { mutableStateOf<AdbStreamSession?>(null) }
    var starting by remember { mutableStateOf(false) }
    val termBuffer = remember { AnsiTerminalBuffer(MAX_TERMINAL_LINES) }
    var bufferRev by remember { mutableStateOf(0) }
    val lines = remember(bufferRev) { termBuffer.snapshotLines() }
    var inputCmd by remember { mutableStateOf("") }
    val history = remember { mutableStateListOf<String>() }
    var historyIdx by remember { mutableStateOf(-1) }
    val listState = rememberLazyListState()
    val scope = rememberCoroutineScope()
    @Suppress("DEPRECATION")
    val clipboard = LocalClipboardManager.current

    fun appendTerminalChunk(rawChunk: String) {
        termBuffer.feed(rawChunk)
        bufferRev = termBuffer.revision
    }

    fun appendNotice(text: String) {
        termBuffer.appendSystemLine(text)
        bufferRev = termBuffer.revision
    }

    fun startSession() {
        val currentMode = mode
        if (currentMode != TerminalMode.Ubuntu && !bridge.supported && !bridge.localShellSupported) return
        if (currentMode == TerminalMode.Ubuntu && !hybridBridge.supported) return
        if (currentMode == TerminalMode.Adb && !adbConnected && adbState.connectedHostPort == null) {
            appendNotice("Wireless ADB is not connected. Tap 'Wireless ADB' above to pair or connect.")
            return
        }
        session?.close()
        session = null
        starting = true
        scope.launch {
            val opened = when (currentMode) {
                TerminalMode.Ubuntu -> hybridBridge.openEmbeddedUbuntuShell(
                    workDir = backend?.project?.rootPath,
                ) { chunk ->
                    scope.launch { appendTerminalChunk(chunk) }
                }
                TerminalMode.Adb, TerminalMode.Local -> bridge.openInteractiveShell(
                    useAdb = currentMode == TerminalMode.Adb,
                    workDir = backend?.project?.rootPath,
                ) { chunk ->
                    scope.launch { appendTerminalChunk(chunk) }
                }
            }
            starting = false
            if (opened != null) {
                session = opened
                val modeName = when (currentMode) {
                    TerminalMode.Adb -> "Wireless ADB Shell"
                    TerminalMode.Local -> "Local PTY Shell"
                    TerminalMode.Ubuntu -> "Inbuilt Ubuntu 24.04 PTY"
                }
                appendNotice("[$modeName connected]")
            } else {
                val label = when (currentMode) {
                    TerminalMode.Adb -> "ADB"
                    TerminalMode.Local -> "local"
                    TerminalMode.Ubuntu -> "Ubuntu"
                }
                appendNotice("[Unable to start $label shell]")
            }
        }
    }

    // Automatically open local/Ubuntu shell or connected ADB shell once ready, and clean up on dispose.
    LaunchedEffect(mode, adbConnected) {
        val current = session
        if (mode == TerminalMode.Adb && adbConnected && current == null && !starting) {
            startSession()
        } else if (mode == TerminalMode.Local && bridge.localShellSupported && current == null && !starting) {
            startSession()
        } else if (mode == TerminalMode.Ubuntu && hybridBridge.supported && current == null && !starting) {
            hybridBridge.refreshEmbeddedLinux()
            if (hybridBridge.state.value.embeddedLinux.rootfsInstalled) {
                startSession()
            } else {
                appendNotice("Ubuntu 24.04 is not installed yet. Open Gradle / Cloud → Inbuilt Ubuntu to set it up.")
            }
        }
    }

    DisposableEffect(Unit) {
        onDispose {
            session?.close()
            session = null
        }
    }

    val totalLines = lines.size
    LaunchedEffect(totalLines, bufferRev) {
        if (totalLines > 0) {
            listState.animateScrollToItem((totalLines - 1).coerceAtLeast(0))
        }
    }

    fun submitCommand() {
        val cmd = inputCmd
        inputCmd = ""
        historyIdx = -1
        if (cmd.isNotBlank()) {
            history.remove(cmd)
            history.add(0, cmd)
            if (history.size > 50) history.removeAt(history.lastIndex)
        }
        val active = session
        if (active == null) {
            appendNotice("No active shell session — tap Start or switch to Local Shell.")
            return
        }
        scope.launch(Dispatchers.IO) {
            runCatching {
                if (cmd.isNotEmpty()) {
                    active.sendInput(cmd)
                    delay(35L)
                }
                active.sendInput("\r")
            }
        }
    }

    fun sendRawKey(seq: String) {
        val active = session ?: return
        scope.launch(Dispatchers.IO) { runCatching { active.sendInput(seq) } }
    }

    Column(modifier, verticalArrangement = Arrangement.spacedBy(6.dp)) {
        // Mode & quick actions bar
        Row(
            Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            if (bridge.supported) {
                TerminalChipPill(
                    text = "ADB Shell",
                    selected = mode == TerminalMode.Adb,
                    onClick = {
                        if (mode != TerminalMode.Adb) {
                            session?.close(); session = null
                            mode = TerminalMode.Adb
                        }
                    },
                )
            }
            if (bridge.localShellSupported) {
                TerminalChipPill(
                    text = "Local Shell",
                    selected = mode == TerminalMode.Local,
                    onClick = {
                        if (mode != TerminalMode.Local) {
                            session?.close(); session = null
                            mode = TerminalMode.Local
                        }
                    },
                )
            }
            if (hybridBridge.supported) {
                TerminalChipPill(
                    text = if (hybridState.embeddedLinux.rootfsInstalled) "Ubuntu" else "Ubuntu (setup)",
                    selected = mode == TerminalMode.Ubuntu,
                    onClick = {
                        if (mode != TerminalMode.Ubuntu) {
                            session?.close(); session = null
                            mode = TerminalMode.Ubuntu
                        }
                    },
                )
            }
            TerminalChipPill(
                text = if (session != null) "Restart" else if (starting) "Starting…" else "Start",
                selected = false,
                onClick = { startSession() },
            )
            if (mode == TerminalMode.Adb && !adbConnected) {
                Chip(
                    "Pair / Connect ADB",
                    fill = MaterialTheme.colorScheme.primaryContainer,
                    textColor = MaterialTheme.colorScheme.primary,
                    modifier = Modifier.clip(RoundedCornerShape(999.dp)).clickable { onOpenWirelessAdb() },
                )
            }
            TerminalChipPill("Enter", selected = false) {
                if (inputCmd.isNotEmpty()) submitCommand() else sendRawKey("\r")
            }
            TerminalChipPill("Esc", selected = false) { sendRawKey("\u001b") }
            TerminalChipPill("Tab", selected = false) { sendRawKey("\t") }
            TerminalChipPill("Ctrl+C", selected = false) {
                val active = session ?: return@TerminalChipPill
                scope.launch(Dispatchers.IO) { runCatching { active.sendCtrlC() } }
            }
            TerminalChipPill("Ctrl+D", selected = false) { sendRawKey("\u0004") }
            TerminalChipPill("Ctrl+L", selected = false) { sendRawKey("\u000c") }
            TerminalIconPill(CaIcons.chevronLeft, "Arrow Left") { sendRawKey("\u001b[D") }
            TerminalIconPill(CaIcons.chevronRight, "Arrow Right") { sendRawKey("\u001b[C") }
            TerminalIconPill(CaIcons.chevronUp, "Arrow Up") { sendRawKey("\u001b[A") }
            TerminalIconPill(CaIcons.chevronDown, "Arrow Down") { sendRawKey("\u001b[B") }
            TerminalChipPill("Hist", selected = false) {
                if (history.isNotEmpty()) {
                    historyIdx = (historyIdx + 1).coerceAtMost(history.lastIndex)
                    inputCmd = history[historyIdx]
                }
            }
            IconButtonCa(CaIcons.expand, "Open full-screen Terminal", openTerminalFull, boxSize = 28, iconSize = 15)
            IconButtonCa(CaIcons.trash, "Clear terminal", onClick = {
                termBuffer.clear()
                bufferRev = termBuffer.revision
            })
            IconButtonCa(CaIcons.copy, "Copy terminal output", onClick = {
                clipboard.setText(AnnotatedString(termBuffer.plainText()))
            })
        }

        // Scrollable console output
        LtrContent {
            Box(
                Modifier.fillMaxWidth().weight(1f)
                    .clip(RoundedCornerShape(Ca.radius.md))
                    .background(Ide.colors.consoleBg)
                    .border(1.dp, MaterialTheme.colorScheme.outlineVariant, RoundedCornerShape(Ca.radius.md))
                    .padding(horizontal = 10.dp, vertical = 8.dp),
            ) {
                if (totalLines == 0) {
                    val hint = when {
                        !bridge.supported && !bridge.localShellSupported && !hybridBridge.supported ->
                            "Terminal shell is available on Android (Wireless ADB, Local Shell & Inbuilt Ubuntu)."
                        mode == TerminalMode.Adb && !adbConnected ->
                            "Connect Wireless ADB to run interactive `adb shell` commands, or switch to Local Shell / Ubuntu."
                        mode == TerminalMode.Ubuntu && !hybridState.embeddedLinux.rootfsInstalled ->
                            "Install Ubuntu 24.04 from Gradle / Cloud → Inbuilt Ubuntu first."
                        mode == TerminalMode.Ubuntu ->
                            "Ubuntu 24.04 shell connected at /workspace (e.g. `java -version`, `./gradlew assembleDebug`)."
                        else -> "Type a shell command below (e.g. `pm list packages -3`, `ls -la`, `getprop`)."
                    }
                    Text(hint, style = Ide.type.codeSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                } else {
                    val defaultFg = MaterialTheme.colorScheme.onSurface
                    val defaultBg = Ide.colors.consoleBg
                    SelectionContainer {
                        LazyColumn(state = listState, modifier = Modifier.fillMaxSize()) {
                            itemsIndexed(lines) { _, line ->
                                Text(
                                    renderAnsiLine(line, defaultFg, defaultBg),
                                    style = Ide.type.codeSmall,
                                    color = defaultFg,
                                )
                            }
                        }
                    }
                }
            }
        }

        // Command input bar
        Row(
            Modifier.fillMaxWidth()
                .background(MaterialTheme.colorScheme.surfaceContainerHigh, RoundedCornerShape(Ca.radius.control))
                .border(1.dp, MaterialTheme.colorScheme.outlineVariant, RoundedCornerShape(Ca.radius.control))
                .padding(horizontal = 10.dp, vertical = 6.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Text(
                when (mode) {
                    TerminalMode.Adb -> "adb$"
                    TerminalMode.Ubuntu -> "ubuntu$"
                    TerminalMode.Local -> "$"
                },
                style = Ide.type.codeSmall,
                fontWeight = FontWeight.Bold,
                color = MaterialTheme.colorScheme.primary,
            )
            Box(Modifier.weight(1f)) {
                if (inputCmd.isEmpty()) {
                    Text(
                        when (mode) {
                            TerminalMode.Adb -> "Enter ADB shell command…"
                            TerminalMode.Ubuntu -> "Enter Ubuntu command…"
                            TerminalMode.Local -> "Enter shell command…"
                        },
                        style = Ide.type.codeSmall,
                        color = MaterialTheme.colorScheme.outline,
                    )
                }
                BasicTextField(
                    value = inputCmd,
                    onValueChange = { next ->
                        if (next.contains('\n') || next.contains('\r')) {
                            inputCmd = next.replace("\r", "").replace("\n", "")
                            submitCommand()
                        } else {
                            inputCmd = next
                        }
                    },
                    singleLine = true,
                    textStyle = Ide.type.codeSmall.copy(color = MaterialTheme.colorScheme.onSurface),
                    cursorBrush = SolidColor(MaterialTheme.colorScheme.primary),
                    keyboardOptions = KeyboardOptions(imeAction = ImeAction.Send),
                    keyboardActions = KeyboardActions(onSend = { submitCommand() }),
                    modifier = Modifier.fillMaxWidth().onPreviewKeyEvent { ev ->
                        if (ev.type == KeyEventType.KeyDown && ev.key == Key.Enter) {
                            submitCommand()
                            true
                        } else if (ev.type == KeyEventType.KeyDown && ev.key == Key.DirectionUp && history.isNotEmpty()) {
                            historyIdx = (historyIdx + 1).coerceAtMost(history.lastIndex)
                            inputCmd = history[historyIdx]
                            true
                        } else if (ev.type == KeyEventType.KeyDown && ev.key == Key.DirectionDown) {
                            when {
                                historyIdx > 0 -> { historyIdx--; inputCmd = history[historyIdx] }
                                historyIdx == 0 -> { historyIdx = -1; inputCmd = "" }
                            }
                            true
                        } else {
                            false
                        }
                    },
                )
            }
            Box(
                Modifier.clip(RoundedCornerShape(Ca.radius.pill))
                    .background(MaterialTheme.colorScheme.primary)
                    .clickable { submitCommand() }
                    .padding(horizontal = 12.dp, vertical = 5.dp),
            ) {
                Text(
                    "Run",
                    style = MaterialTheme.typography.labelSmall,
                    fontWeight = FontWeight.SemiBold,
                    color = MaterialTheme.colorScheme.onPrimary,
                )
            }
        }
    }
}

internal fun renderAnsiLine(line: TerminalLine, defaultFg: Color, defaultBg: Color): AnnotatedString {
    if (line.spans.isEmpty()) return AnnotatedString("")
    return buildAnnotatedString {
        for (span in line.spans) {
            val st = span.style
            val fgColor = ansiColorToArgb(st.fg)?.let { Color(it) } ?: defaultFg
            val bgColor = ansiColorToArgb(st.bg)?.let { Color(it) } ?: Color.Unspecified
            val effFg = if (st.has(AnsiStyle.INVERSE)) (if (bgColor == Color.Unspecified) defaultBg else bgColor) else fgColor
            val effBg = if (st.has(AnsiStyle.INVERSE)) fgColor else bgColor
            val finalFg = if (st.has(AnsiStyle.DIM)) effFg.copy(alpha = 0.65f) else effFg
            val start = length
            append(span.text)
            if (st != AnsiStyle.PLAIN) {
                addStyle(
                    SpanStyle(
                        color = finalFg,
                        background = effBg,
                        fontWeight = if (st.has(AnsiStyle.BOLD)) FontWeight.Bold else null,
                        fontStyle = if (st.has(AnsiStyle.ITALIC)) FontStyle.Italic else null,
                        textDecoration = when {
                            st.has(AnsiStyle.UNDERLINE) && st.has(AnsiStyle.STRIKE) -> TextDecoration.combine(listOf(TextDecoration.Underline, TextDecoration.LineThrough))
                            st.has(AnsiStyle.UNDERLINE) -> TextDecoration.Underline
                            st.has(AnsiStyle.STRIKE) -> TextDecoration.LineThrough
                            else -> null
                        },
                    ),
                    start,
                    length,
                )
            }
        }
    }
}

@Composable
private fun TerminalChipPill(
    text: String,
    selected: Boolean,
    onClick: () -> Unit,
) {
    Chip(
        text = text,
        fill = if (selected) MaterialTheme.colorScheme.primaryContainer else MaterialTheme.colorScheme.surfaceContainerHigh,
        textColor = if (selected) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant,
        modifier = Modifier.clip(RoundedCornerShape(999.dp)).clickable(onClick = onClick),
    )
}

@Composable
private fun TerminalIconPill(
    icon: androidx.compose.ui.graphics.vector.ImageVector,
    contentDescription: String,
    onClick: () -> Unit,
) {
    Box(
        Modifier
            .clip(RoundedCornerShape(999.dp))
            .background(MaterialTheme.colorScheme.surfaceContainerHigh)
            .clickable(onClick = onClick)
            .padding(horizontal = 8.dp, vertical = 4.dp),
        contentAlignment = Alignment.Center,
    ) {
        Icon(
            icon,
            contentDescription = contentDescription,
            modifier = Modifier.size(14.dp),
            tint = MaterialTheme.colorScheme.onSurfaceVariant,
        )
    }
}
