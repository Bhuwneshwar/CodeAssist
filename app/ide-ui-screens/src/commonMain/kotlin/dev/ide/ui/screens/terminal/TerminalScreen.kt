package dev.ide.ui.screens.terminal

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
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
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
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
import dev.ide.ui.LocalInAppBrowserOpener
import dev.ide.ui.LocalWirelessAdbOpener
import dev.ide.ui.LtrContent
import dev.ide.ui.backend.AdbConnectionStatus
import dev.ide.ui.backend.IdeBackend
import dev.ide.ui.backend.LocalDeviceAdbBridge
import dev.ide.ui.backend.LocalHybridGradleBridge
import dev.ide.ui.components.Chip
import dev.ide.ui.components.ExpressiveScaffold
import dev.ide.ui.components.IconButtonCa
import dev.ide.ui.icons.CaIcons
import dev.ide.ui.screens.renderAnsiLine
import dev.ide.ui.theme.Ca
import dev.ide.ui.theme.Ide
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/**
 * Full-screen separate multi-tab inbuilt Terminal (`Screen.Terminal`).
 * Sessions stay alive in [sessions] across Editor / Browser navigation until a tab is explicitly closed.
 */
@Composable
fun TerminalScreen(
    backend: IdeBackend?,
    sessions: TerminalSessionManager,
    onBack: () -> Unit,
) {
    val adbBridge = LocalDeviceAdbBridge.current
    val hybridBridge = LocalHybridGradleBridge.current
    val openAdb = LocalWirelessAdbOpener.current
    val openBrowser = LocalInAppBrowserOpener.current
    val adbState by adbBridge.state.collectAsState()
    val hybridState by hybridBridge.state.collectAsState()
    val adbConnected = adbState.status == AdbConnectionStatus.CONNECTED
    val scope = rememberCoroutineScope()
    @Suppress("DEPRECATION")
    val clipboard = LocalClipboardManager.current

    fun startTab(tab: TerminalTabState) {
        if (tab.starting) return
        if (tab.mode == TerminalBackendMode.Adb && !adbConnected && adbState.connectedHostPort == null) {
            tab.buffer.appendSystemLine("Wireless ADB is not connected. Tap 'Pair ADB' to connect.")
            tab.bufferRev = tab.buffer.revision
            return
        }
        tab.session?.close()
        tab.session = null
        tab.starting = true
        val workDir = tab.workDir ?: backend?.project?.rootPath
        scope.launch {
            val opened = when (tab.mode) {
                TerminalBackendMode.Ubuntu -> {
                    hybridBridge.refreshEmbeddedLinux()
                    if (!hybridBridge.state.value.embeddedLinux.rootfsInstalled) {
                        tab.buffer.appendSystemLine("Ubuntu 24.04 is not installed yet. Open Gradle / Cloud → Inbuilt Ubuntu first.")
                        tab.bufferRev = tab.buffer.revision
                        null
                    } else {
                        hybridBridge.openEmbeddedUbuntuShell(workDir) { chunk ->
                            scope.launch {
                                tab.buffer.feed(chunk)
                                tab.bufferRev = tab.buffer.revision
                                val urls = TerminalSessionManager.extractUrls(chunk)
                                if (urls.isNotEmpty()) {
                                    tab.detectedUrls = (urls + tab.detectedUrls).distinct().take(6)
                                }
                            }
                        }
                    }
                }
                TerminalBackendMode.Adb, TerminalBackendMode.Local -> adbBridge.openInteractiveShell(
                    useAdb = tab.mode == TerminalBackendMode.Adb,
                    workDir = workDir,
                ) { chunk ->
                    scope.launch {
                        tab.buffer.feed(chunk)
                        tab.bufferRev = tab.buffer.revision
                        val urls = TerminalSessionManager.extractUrls(chunk)
                        if (urls.isNotEmpty()) {
                            tab.detectedUrls = (urls + tab.detectedUrls).distinct().take(6)
                        }
                    }
                }
            }
            tab.starting = false
            if (opened != null) {
                tab.session = opened
                tab.buffer.appendSystemLine("[${tab.title} connected]")
            } else if (tab.mode != TerminalBackendMode.Ubuntu || hybridBridge.state.value.embeddedLinux.rootfsInstalled) {
                tab.buffer.appendSystemLine("[Unable to start ${tab.mode.label} shell]")
            }
            tab.bufferRev = tab.buffer.revision
        }
    }

    LaunchedEffect(Unit) {
        if (hybridBridge.supported) hybridBridge.refreshEmbeddedLinux()
        if (sessions.tabs.isEmpty()) {
            val defaultMode = when {
                hybridBridge.supported && hybridBridge.state.value.embeddedLinux.rootfsInstalled -> TerminalBackendMode.Ubuntu
                adbBridge.localShellSupported -> TerminalBackendMode.Local
                else -> TerminalBackendMode.Adb
            }
            val first = sessions.createTab(defaultMode, backend?.project?.rootPath)
            startTab(first)
        }
    }

    val activeTab = sessions.activeTab
    var inputCmd by remember(activeTab?.id) { mutableStateOf("") }
    var historyIdx by remember(activeTab?.id) { mutableStateOf(-1) }
    val listState = rememberLazyListState()

    val lines = remember(activeTab?.id, activeTab?.bufferRev) {
        activeTab?.buffer?.snapshotLines().orEmpty()
    }
    LaunchedEffect(activeTab?.id, lines.size, activeTab?.bufferRev) {
        if (lines.isNotEmpty()) listState.animateScrollToItem((lines.size - 1).coerceAtLeast(0))
    }

    fun submit() {
        val tab = activeTab ?: return
        val cmd = inputCmd
        inputCmd = ""
        historyIdx = -1
        if (cmd.isNotBlank()) {
            tab.history.remove(cmd)
            tab.history.add(0, cmd)
            if (tab.history.size > 50) tab.history.removeAt(tab.history.lastIndex)
        }
        val activeSession = tab.session
        if (activeSession == null) {
            startTab(tab)
            return
        }
        scope.launch(Dispatchers.IO) {
            runCatching {
                if (cmd.isNotEmpty()) {
                    activeSession.sendInput(cmd)
                    delay(35L)
                }
                activeSession.sendInput("\r")
            }
        }
    }

    fun sendRaw(seq: String) {
        val activeSession = activeTab?.session ?: return
        scope.launch(Dispatchers.IO) { runCatching { activeSession.sendInput(seq) } }
    }

    ExpressiveScaffold(
        title = "Inbuilt Terminal",
        onBack = onBack,
    ) { padding ->
        Column(
            Modifier.fillMaxSize().padding(padding).padding(horizontal = 10.dp, vertical = 6.dp),
            verticalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            // Top bar: tabs + new session + Browser switcher + zoom
            Row(
                Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                sessions.tabs.forEach { tab ->
                    val selected = tab.id == activeTab?.id
                    Row(
                        Modifier.clip(RoundedCornerShape(Ca.radius.pill))
                            .background(if (selected) MaterialTheme.colorScheme.primaryContainer else MaterialTheme.colorScheme.surfaceContainerHigh)
                            .clickable { sessions.selectTab(tab.id) }
                            .padding(start = 10.dp, end = 6.dp, top = 5.dp, bottom = 5.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(4.dp),
                    ) {
                        Text(
                            tab.title,
                            style = MaterialTheme.typography.labelSmall,
                            fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Normal,
                            color = if (selected) MaterialTheme.colorScheme.onPrimaryContainer else MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                        Icon(
                            CaIcons.close,
                            contentDescription = "Close ${tab.title}",
                            modifier = Modifier.size(13.dp).clickable { sessions.closeTab(tab.id) },
                            tint = if (selected) MaterialTheme.colorScheme.onPrimaryContainer else MaterialTheme.colorScheme.outline,
                        )
                    }
                }
                if (hybridBridge.supported) {
                    Chip(
                        text = "+ Ubuntu",
                        modifier = Modifier.clickable {
                            val t = sessions.createTab(TerminalBackendMode.Ubuntu, backend?.project?.rootPath)
                            startTab(t)
                        },
                        fill = MaterialTheme.colorScheme.secondaryContainer,
                        textColor = MaterialTheme.colorScheme.onSecondaryContainer,
                    )
                }
                if (adbBridge.localShellSupported) {
                    Chip(
                        text = "+ Local",
                        modifier = Modifier.clickable {
                            val t = sessions.createTab(TerminalBackendMode.Local, backend?.project?.rootPath)
                            startTab(t)
                        },
                    )
                }
                if (adbBridge.supported) {
                    Chip(
                        text = "+ ADB",
                        modifier = Modifier.clickable {
                            val t = sessions.createTab(TerminalBackendMode.Adb, null)
                            startTab(t)
                        },
                    )
                }
                Chip(
                    text = "Browser",
                    modifier = Modifier.clickable { openBrowser(null) },
                    fill = MaterialTheme.colorScheme.tertiaryContainer,
                    textColor = MaterialTheme.colorScheme.onTertiaryContainer,
                )
            }

            // Control & extra keys bar
            Row(
                Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(5.dp),
            ) {
                activeTab?.let { tab ->
                    Chip(
                        text = if (tab.session != null) "Restart" else if (tab.starting) "Starting…" else "Start",
                        modifier = Modifier.clickable { startTab(tab) },
                        fill = MaterialTheme.colorScheme.primaryContainer,
                        textColor = MaterialTheme.colorScheme.onPrimaryContainer,
                    )
                    if (tab.mode == TerminalBackendMode.Adb && !adbConnected) {
                        Chip(
                            text = "Pair ADB",
                            modifier = Modifier.clickable { openAdb() },
                            fill = Ide.colors.warning.copy(alpha = 0.18f),
                            textColor = Ide.colors.warning,
                        )
                    }
                }
                Chip(text = "Enter", modifier = Modifier.clickable {
                    if (inputCmd.isNotEmpty()) submit() else sendRaw("\r")
                })
                listOf(
                    "Esc" to "\u001b",
                    "Tab" to "\t",
                    "Ctrl+D" to "\u0004",
                    "Ctrl+L" to "\u000c",
                    "/" to "/",
                    "-" to "-",
                    "|" to "|",
                    "~" to "~",
                    ":" to ":",
                ).forEach { (label, seq) ->
                    Chip(text = label, modifier = Modifier.clickable { sendRaw(seq) })
                }
                Chip(text = "Ctrl+C", modifier = Modifier.clickable {
                    val s = activeTab?.session ?: return@clickable
                    scope.launch(Dispatchers.IO) { runCatching { s.sendCtrlC() } }
                })
                TerminalArrowPill(CaIcons.chevronLeft, "Arrow Left") { sendRaw("\u001b[D") }
                TerminalArrowPill(CaIcons.chevronRight, "Arrow Right") { sendRaw("\u001b[C") }
                TerminalArrowPill(CaIcons.chevronUp, "Arrow Up") { sendRaw("\u001b[A") }
                TerminalArrowPill(CaIcons.chevronDown, "Arrow Down") { sendRaw("\u001b[B") }
                Chip(text = "Hist", modifier = Modifier.clickable {
                    val h = activeTab?.history ?: return@clickable
                    if (h.isNotEmpty()) {
                        historyIdx = (historyIdx + 1).coerceAtMost(h.lastIndex)
                        inputCmd = h[historyIdx]
                    }
                })
                Chip(text = "A-", modifier = Modifier.clickable { sessions.adjustFontScale(-0.1f) })
                Chip(text = "A+", modifier = Modifier.clickable { sessions.adjustFontScale(0.1f) })
                IconButtonCa(CaIcons.copy, "Copy output", {
                    activeTab?.let { clipboard.setText(AnnotatedString(it.buffer.plainText())) }
                }, boxSize = 26, iconSize = 14)
                IconButtonCa(CaIcons.trash, "Clear output", {
                    activeTab?.let {
                        it.buffer.clear()
                        it.detectedUrls = emptyList()
                        it.bufferRev = it.buffer.revision
                    }
                }, boxSize = 26, iconSize = 14)
            }

            // Detected URLs bar — tap any URL printed in terminal to open directly in Inbuilt Browser!
            val urls = activeTab?.detectedUrls.orEmpty()
            if (urls.isNotEmpty()) {
                Row(
                    Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    Text("Links:", style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.outline)
                    urls.forEach { u ->
                        Chip(
                            text = u.removePrefix("https://").removePrefix("http://").take(32),
                            modifier = Modifier.clickable { openBrowser(u) },
                            fill = MaterialTheme.colorScheme.secondaryContainer,
                            textColor = MaterialTheme.colorScheme.onSecondaryContainer,
                        )
                    }
                }
            }

            // Console buffer
            val scaledCode = Ide.type.codeSmall.copy(
                fontSize = Ide.type.codeSmall.fontSize * sessions.fontScale,
                lineHeight = Ide.type.codeSmall.lineHeight * sessions.fontScale,
            )
            LtrContent {
                Box(
                    Modifier.fillMaxWidth().weight(1f)
                        .clip(RoundedCornerShape(Ca.radius.md))
                        .background(Ide.colors.consoleBg)
                        .border(1.dp, MaterialTheme.colorScheme.outlineVariant, RoundedCornerShape(Ca.radius.md))
                        .padding(horizontal = 10.dp, vertical = 8.dp),
                ) {
                    if (activeTab == null) {
                        Text(
                            "No open terminal tab. Tap + Ubuntu, + Local, or + ADB above.",
                            style = scaledCode,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    } else if (lines.isEmpty()) {
                        val note = if (activeTab.mode == TerminalBackendMode.Ubuntu && !hybridState.embeddedLinux.rootfsInstalled) {
                            "Ubuntu 24.04 is not installed yet — install it from Gradle / Cloud → Inbuilt Ubuntu."
                        } else {
                            "${activeTab.title} ready. Type a command below."
                        }
                        Text(note, style = scaledCode, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    } else {
                        val fg = MaterialTheme.colorScheme.onSurface
                        val bg = Ide.colors.consoleBg
                        SelectionContainer {
                            LazyColumn(state = listState, modifier = Modifier.fillMaxSize()) {
                                itemsIndexed(lines) { _, line ->
                                    Text(renderAnsiLine(line, fg, bg), style = scaledCode, color = fg)
                                }
                            }
                        }
                    }
                }
            }

            // Input bar
            Row(
                Modifier.fillMaxWidth()
                    .background(MaterialTheme.colorScheme.surfaceContainerHigh, RoundedCornerShape(Ca.radius.control))
                    .border(1.dp, MaterialTheme.colorScheme.outlineVariant, RoundedCornerShape(Ca.radius.control))
                    .padding(horizontal = 10.dp, vertical = 8.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Text(
                    activeTab?.mode?.prompt ?: "$",
                    style = Ide.type.codeSmall,
                    fontWeight = FontWeight.Bold,
                    color = MaterialTheme.colorScheme.primary,
                )
                Box(Modifier.weight(1f)) {
                    if (inputCmd.isEmpty()) {
                        Text(
                            "Enter command…",
                            style = Ide.type.codeSmall,
                            color = MaterialTheme.colorScheme.outline,
                        )
                    }
                    BasicTextField(
                        value = inputCmd,
                        onValueChange = { next ->
                            if (next.contains('\n') || next.contains('\r')) {
                                inputCmd = next.replace("\r", "").replace("\n", "")
                                submit()
                            } else {
                                inputCmd = next
                            }
                        },
                        singleLine = true,
                        textStyle = Ide.type.codeSmall.copy(color = MaterialTheme.colorScheme.onSurface),
                        cursorBrush = SolidColor(MaterialTheme.colorScheme.primary),
                        keyboardOptions = KeyboardOptions(imeAction = ImeAction.Send),
                        keyboardActions = KeyboardActions(onSend = { submit() }),
                        modifier = Modifier.fillMaxWidth().onPreviewKeyEvent { ev ->
                            if (ev.type == KeyEventType.KeyDown && ev.key == Key.Enter) {
                                submit(); true
                            } else false
                        },
                    )
                }
                Chip(
                    text = "Run",
                    modifier = Modifier.clickable { submit() },
                    fill = MaterialTheme.colorScheme.primaryContainer,
                    textColor = MaterialTheme.colorScheme.onPrimaryContainer,
                )
            }
        }
    }
}

@Composable
private fun TerminalArrowPill(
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
