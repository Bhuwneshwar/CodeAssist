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
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.unit.dp
import dev.ide.ui.LocalWirelessAdbOpener
import dev.ide.ui.LtrContent
import dev.ide.ui.backend.AdbConnectionStatus
import dev.ide.ui.backend.AdbStreamSession
import dev.ide.ui.backend.AnsiParser
import dev.ide.ui.backend.IdeBackend
import dev.ide.ui.backend.LocalDeviceAdbBridge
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
    val adbState by bridge.state.collectAsState()
    val adbConnected = adbState.status == AdbConnectionStatus.CONNECTED

    var useAdb by remember(adbConnected, bridge.localShellSupported) {
        mutableStateOf(adbConnected || !bridge.localShellSupported)
    }
    var session by remember { mutableStateOf<AdbStreamSession?>(null) }
    var starting by remember { mutableStateOf(false) }
    val lines = remember { mutableStateListOf<String>() }
    val partialLine = remember { StringBuilder() }
    val ansiParser = remember { AnsiParser() }
    var inputCmd by remember { mutableStateOf("") }
    val history = remember { mutableStateListOf<String>() }
    var historyIdx by remember { mutableStateOf(-1) }
    val listState = rememberLazyListState()
    val scope = rememberCoroutineScope()
    @Suppress("DEPRECATION")
    val clipboard = LocalClipboardManager.current

    fun appendTerminalChunk(rawChunk: String) {
        val clean = StringBuilder()
        ansiParser.feed(rawChunk) { text, _ -> clean.append(text) }
        val normalized = clean.toString().replace("\r\n", "\n")
        for (ch in normalized) {
            when (ch) {
                '\n' -> {
                    lines.add(partialLine.toString())
                    partialLine.setLength(0)
                    if (lines.size > MAX_TERMINAL_LINES) lines.removeAt(0)
                }
                '\r' -> partialLine.setLength(0)
                '\b' -> if (partialLine.isNotEmpty()) partialLine.setLength(partialLine.length - 1)
                else -> if (ch >= ' ' || ch == '\t') partialLine.append(ch)
            }
        }
    }

    fun startSession() {
        if (!bridge.supported && !bridge.localShellSupported) return
        val wantAdb = useAdb
        if (wantAdb && !adbConnected && adbState.connectedHostPort == null) {
            lines.add("Wireless ADB is not connected. Tap 'Wireless ADB' above to pair or connect.")
            return
        }
        session?.close()
        session = null
        starting = true
        scope.launch {
            val opened = bridge.openInteractiveShell(
                useAdb = wantAdb,
                workDir = backend?.project?.rootPath,
            ) { chunk ->
                scope.launch {
                    appendTerminalChunk(chunk)
                }
            }
            starting = false
            if (opened != null) {
                session = opened
                val modeName = if (wantAdb) "Wireless ADB Shell" else "Local Shell"
                lines.add("[$modeName connected]")
            } else {
                lines.add("[Unable to start ${if (wantAdb) "ADB" else "local"} shell]")
            }
        }
    }

    // Automatically open local shell or connected ADB shell once ready, and clean up on dispose.
    LaunchedEffect(useAdb, adbConnected) {
        val current = session
        if (useAdb && adbConnected && current == null && !starting) {
            startSession()
        } else if (!useAdb && bridge.localShellSupported && current == null && !starting) {
            startSession()
        }
    }

    DisposableEffect(Unit) {
        onDispose {
            session?.close()
            session = null
        }
    }

    val totalLines = lines.size + if (partialLine.isNotEmpty()) 1 else 0
    LaunchedEffect(totalLines) {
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
            lines.add("No active shell session — tap Start or switch to Local Shell.")
            return
        }
        if (!useAdb) {
            lines.add("$ $cmd")
        }
        scope.launch(Dispatchers.IO) {
            runCatching { active.sendInput(cmd + "\n") }
        }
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
                    selected = useAdb,
                    onClick = {
                        if (!useAdb) {
                            session?.close(); session = null
                            useAdb = true
                        }
                    },
                )
            }
            if (bridge.localShellSupported) {
                TerminalChipPill(
                    text = "Local Shell",
                    selected = !useAdb,
                    onClick = {
                        if (useAdb) {
                            session?.close(); session = null
                            useAdb = false
                        }
                    },
                )
            }
            TerminalChipPill(
                text = if (session != null) "Restart" else if (starting) "Starting…" else "Start",
                selected = false,
                onClick = { startSession() },
            )
            if (useAdb && !adbConnected) {
                Chip(
                    "Pair / Connect ADB",
                    fill = MaterialTheme.colorScheme.primaryContainer,
                    textColor = MaterialTheme.colorScheme.primary,
                    modifier = Modifier.clip(RoundedCornerShape(999.dp)).clickable { onOpenWirelessAdb() },
                )
            }
            TerminalChipPill("Ctrl+C", selected = false) {
                val active = session ?: return@TerminalChipPill
                scope.launch(Dispatchers.IO) { runCatching { active.sendCtrlC() } }
            }
            TerminalChipPill("Tab", selected = false) {
                val active = session ?: return@TerminalChipPill
                scope.launch(Dispatchers.IO) { runCatching { active.sendInput("\t") } }
            }
            TerminalChipPill("↑", selected = false) {
                if (history.isNotEmpty()) {
                    historyIdx = (historyIdx + 1).coerceAtMost(history.lastIndex)
                    inputCmd = history[historyIdx]
                }
            }
            TerminalChipPill("↓", selected = false) {
                when {
                    historyIdx > 0 -> { historyIdx--; inputCmd = history[historyIdx] }
                    historyIdx == 0 -> { historyIdx = -1; inputCmd = "" }
                }
            }
            IconButtonCa(CaIcons.trash, "Clear terminal", onClick = {
                lines.clear()
                partialLine.setLength(0)
            })
            IconButtonCa(CaIcons.copy, "Copy terminal output", onClick = {
                val full = buildString {
                    lines.forEach { appendLine(it) }
                    if (partialLine.isNotEmpty()) append(partialLine)
                }
                clipboard.setText(AnnotatedString(full))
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
                        !bridge.supported && !bridge.localShellSupported ->
                            "Terminal shell is available on Android (Wireless ADB & Local Shell)."
                        useAdb && !adbConnected ->
                            "Connect Wireless ADB to run interactive `adb shell` commands, or switch to Local Shell."
                        else -> "Type a shell command below (e.g. `pm list packages -3`, `ls -la`, `getprop`)."
                    }
                    Text(hint, style = Ide.type.codeSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                } else {
                    SelectionContainer {
                        LazyColumn(state = listState, modifier = Modifier.fillMaxSize()) {
                            itemsIndexed(lines) { _, line ->
                                Text(line, style = Ide.type.codeSmall, color = MaterialTheme.colorScheme.onSurface)
                            }
                            if (partialLine.isNotEmpty()) {
                                item {
                                    Text(partialLine.toString(), style = Ide.type.codeSmall, color = MaterialTheme.colorScheme.onSurface)
                                }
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
                if (useAdb) "adb$" else "$",
                style = Ide.type.codeSmall,
                fontWeight = FontWeight.Bold,
                color = MaterialTheme.colorScheme.primary,
            )
            Box(Modifier.weight(1f)) {
                if (inputCmd.isEmpty()) {
                    Text(
                        if (useAdb) "Enter ADB shell command…" else "Enter shell command…",
                        style = Ide.type.codeSmall,
                        color = MaterialTheme.colorScheme.outline,
                    )
                }
                BasicTextField(
                    value = inputCmd,
                    onValueChange = { inputCmd = it },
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
