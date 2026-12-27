package dev.ide.ui.screens.browser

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
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import dev.ide.ui.LocalHostFileActions
import dev.ide.ui.LocalTerminalOpener
import dev.ide.ui.backend.LocalInAppBrowserBridge
import dev.ide.ui.components.Chip
import dev.ide.ui.components.ExpressiveScaffold
import dev.ide.ui.components.IconButtonCa
import dev.ide.ui.icons.CaIcons
import dev.ide.ui.theme.Ca
import dev.ide.ui.theme.Ide

/**
 * Separate inbuilt Developer Browser (`Screen.Browser`) with multi-tabs, smart URL/search bar,
 * `localhost` quick-port chips (for Ubuntu/Termux dev servers), Desktop/Mobile UA toggle,
 * live JS Console drawer, bookmarks start page, and safe external hand-off.
 */
@Composable
fun BrowserScreen(
    sessions: BrowserSessionManager,
    initialUrl: String?,
    onInitialUrlConsumed: () -> Unit,
    onBack: () -> Unit,
) {
    val bridge = LocalInAppBrowserBridge.current
    val fileActions = LocalHostFileActions.current
    val openTerminal = LocalTerminalOpener.current
    @Suppress("DEPRECATION")
    val clipboard = LocalClipboardManager.current

    var showConsole by remember { mutableStateOf(false) }

    LaunchedEffect(Unit) {
        if (sessions.tabs.isEmpty()) sessions.createTab(BROWSER_START_URL)
    }
    LaunchedEffect(initialUrl) {
        if (!initialUrl.isNullOrBlank()) {
            sessions.openUrl(initialUrl)
            onInitialUrlConsumed()
        }
    }

    val activeTab = sessions.activeTab
    var addressInput by remember(activeTab?.id, activeTab?.url) {
        mutableStateOf(if (activeTab?.url == BROWSER_START_URL) "" else activeTab?.url.orEmpty())
    }

    fun navigateTo(raw: String) {
        val tab = activeTab ?: sessions.createTab(BROWSER_START_URL)
        val normalized = BrowserModel.normalizeAddressInput(raw)
        tab.errorMessage = null
        tab.url = normalized
        if (normalized != BROWSER_START_URL) {
            tab.controller?.loadUrl(normalized)
        }
    }

    ExpressiveScaffold(
        title = "Inbuilt Browser",
        onBack = onBack,
    ) { padding ->
        Column(
            Modifier.fillMaxSize().padding(padding).padding(horizontal = 10.dp, vertical = 6.dp),
            verticalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            // Multi-tab bar + Terminal switcher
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
                            tab.title.take(16),
                            style = MaterialTheme.typography.labelSmall,
                            fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Normal,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                            color = if (selected) MaterialTheme.colorScheme.onPrimaryContainer else MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                        Icon(
                            CaIcons.close,
                            contentDescription = "Close tab",
                            modifier = Modifier.size(13.dp).clickable {
                                sessions.closeTab(tab.id)
                                if (sessions.tabs.isEmpty()) sessions.createTab(BROWSER_START_URL)
                            },
                            tint = if (selected) MaterialTheme.colorScheme.onPrimaryContainer else MaterialTheme.colorScheme.outline,
                        )
                    }
                }
                Chip(
                    text = "+ Tab",
                    modifier = Modifier.clickable { sessions.createTab(BROWSER_START_URL) },
                    fill = MaterialTheme.colorScheme.secondaryContainer,
                    textColor = MaterialTheme.colorScheme.onSecondaryContainer,
                )
                Chip(
                    text = "Terminal",
                    modifier = Modifier.clickable { openTerminal() },
                    fill = MaterialTheme.colorScheme.tertiaryContainer,
                    textColor = MaterialTheme.colorScheme.onTertiaryContainer,
                )
            }

            // Address bar + nav controls
            Row(
                Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(4.dp),
            ) {
                IconButtonCa(
                    CaIcons.arrowLeft,
                    "Back",
                    { activeTab?.controller?.goBack() },
                    boxSize = 28,
                    iconSize = 15,
                )
                IconButtonCa(
                    CaIcons.arrowRight,
                    "Forward",
                    { activeTab?.controller?.goForward() },
                    boxSize = 28,
                    iconSize = 15,
                )
                IconButtonCa(
                    if ((activeTab?.progress ?: 100) < 100) CaIcons.stop else CaIcons.refresh,
                    if ((activeTab?.progress ?: 100) < 100) "Stop" else "Reload",
                    {
                        val tab = activeTab ?: return@IconButtonCa
                        if (tab.progress < 100) tab.controller?.stop()
                        else {
                            tab.errorMessage = null
                            if (tab.url == BROWSER_START_URL) navigateTo(addressInput)
                            else tab.controller?.reload()
                        }
                    },
                    boxSize = 28,
                    iconSize = 15,
                )
                Box(
                    Modifier.weight(1f)
                        .clip(RoundedCornerShape(Ca.radius.control))
                        .background(MaterialTheme.colorScheme.surfaceContainerLow)
                        .border(1.dp, MaterialTheme.colorScheme.outlineVariant, RoundedCornerShape(Ca.radius.control))
                        .padding(horizontal = 8.dp, vertical = 7.dp),
                ) {
                    if (addressInput.isEmpty()) {
                        Text(
                            "Search or enter URL (e.g. localhost:3000)…",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.outline,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                    BasicTextField(
                        value = addressInput,
                        onValueChange = { addressInput = it },
                        singleLine = true,
                        textStyle = MaterialTheme.typography.bodySmall.copy(color = MaterialTheme.colorScheme.onSurface),
                        cursorBrush = SolidColor(MaterialTheme.colorScheme.primary),
                        keyboardOptions = KeyboardOptions(imeAction = ImeAction.Go),
                        keyboardActions = KeyboardActions(onGo = { navigateTo(addressInput) }),
                        modifier = Modifier.fillMaxWidth(),
                    )
                }
                Chip(
                    text = "Go",
                    modifier = Modifier.clickable { navigateTo(addressInput) },
                    fill = MaterialTheme.colorScheme.primaryContainer,
                    textColor = MaterialTheme.colorScheme.onPrimaryContainer,
                )
            }

            // Loading progress strip
            val loadPct = (activeTab?.progress ?: 100).coerceIn(0, 100)
            if (activeTab != null && activeTab.url != BROWSER_START_URL && loadPct < 100) {
                Box(
                    Modifier.fillMaxWidth().height(3.dp)
                        .clip(RoundedCornerShape(Ca.radius.pill))
                        .background(MaterialTheme.colorScheme.surfaceContainerHighest),
                ) {
                    Box(
                        Modifier.fillMaxWidth(loadPct / 100f).height(3.dp)
                            .background(MaterialTheme.colorScheme.primary),
                    )
                }
            }

            // Developer toolbar
            Row(
                Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(5.dp),
            ) {
                Chip(
                    text = "Home",
                    modifier = Modifier.clickable { navigateTo(BROWSER_START_URL) },
                )
                listOf("3000", "5173", "8080", "8000").forEach { port ->
                    Chip(
                        text = ":$port",
                        modifier = Modifier.clickable { navigateTo("http://localhost:$port") },
                    )
                }
                activeTab?.let { tab ->
                    Chip(
                        text = if (tab.desktopMode) "Desktop UA" else "Mobile UA",
                        modifier = Modifier.clickable { tab.desktopMode = !tab.desktopMode },
                        fill = if (tab.desktopMode) MaterialTheme.colorScheme.primaryContainer else MaterialTheme.colorScheme.surfaceContainerHigh,
                        textColor = if (tab.desktopMode) MaterialTheme.colorScheme.onPrimaryContainer else MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    val errCount = tab.consoleEntries.count { it.level.equals("ERROR", ignoreCase = true) }
                    Chip(
                        text = if (errCount > 0) "Console (${tab.consoleEntries.size} • $errCount!)" else "Console (${tab.consoleEntries.size})",
                        modifier = Modifier.clickable { showConsole = !showConsole },
                        fill = if (showConsole || errCount > 0) Ide.colors.warning.copy(alpha = 0.16f) else MaterialTheme.colorScheme.surfaceContainerHigh,
                        textColor = if (errCount > 0) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    if (tab.url != BROWSER_START_URL) {
                        val saved = sessions.isBookmarked(tab.url)
                        Chip(
                            text = if (saved) "Bookmarked" else "Bookmark",
                            modifier = Modifier.clickable { sessions.toggleBookmark(tab.title, tab.url) },
                        )
                        Chip(
                            text = "Copy URL",
                            modifier = Modifier.clickable { clipboard.setText(AnnotatedString(tab.url)) },
                        )
                        if (fileActions.canOpenUrl) {
                            Chip(
                                text = "External",
                                modifier = Modifier.clickable { fileActions.openUrl(tab.url) },
                            )
                        }
                    }
                    Chip(
                        text = "Clear Data",
                        modifier = Modifier.clickable {
                            tab.controller?.clearSiteData()
                            tab.consoleEntries.clear()
                        },
                    )
                }
            }

            activeTab?.errorMessage?.let { err ->
                Text(err, style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.error)
            }

            // Main content area: Developer Start Page OR live guarded WebView
            Box(
                Modifier.weight(1f).fillMaxWidth()
                    .clip(RoundedCornerShape(Ca.radius.md))
                    .border(1.dp, MaterialTheme.colorScheme.outlineVariant, RoundedCornerShape(Ca.radius.md))
                    .background(MaterialTheme.colorScheme.surfaceContainerLowest),
            ) {
                when {
                    activeTab == null || activeTab.url == BROWSER_START_URL -> {
                        val allBookmarks = sessions.customBookmarks + BrowserModel.defaultBookmarks
                        Column(
                            Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(14.dp),
                            verticalArrangement = Arrangement.spacedBy(12.dp),
                        ) {
                            Text("Developer Bookmarks", style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.SemiBold)
                            Text(
                                "Localhost HTTP (:3000, :5173, :8080, :8000) works directly with servers started inside Inbuilt Ubuntu or Local Shell. Public sites use HTTPS.",
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                            allBookmarks.groupBy { it.group }.forEach { (group, items) ->
                                Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                                    Text(group, style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.primary)
                                    Row(
                                        Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),
                                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                                    ) {
                                        items.forEach { bm ->
                                            Column(
                                                Modifier.clip(RoundedCornerShape(Ca.radius.md))
                                                    .background(MaterialTheme.colorScheme.surfaceContainerLow)
                                                    .border(1.dp, MaterialTheme.colorScheme.outlineVariant, RoundedCornerShape(Ca.radius.md))
                                                    .clickable { navigateTo(bm.url) }
                                                    .padding(horizontal = 12.dp, vertical = 10.dp),
                                                verticalArrangement = Arrangement.spacedBy(2.dp),
                                            ) {
                                                Text(bm.title, style = MaterialTheme.typography.labelLarge, fontWeight = FontWeight.Medium)
                                                Text(
                                                    bm.url.removePrefix("https://").removePrefix("http://"),
                                                    style = MaterialTheme.typography.labelSmall,
                                                    color = MaterialTheme.colorScheme.outline,
                                                )
                                            }
                                        }
                                    }
                                }
                            }
                            if (!bridge.supported) {
                                Text(
                                    "WebView host is unavailable on this platform — links will open in your external browser.",
                                    style = MaterialTheme.typography.labelSmall,
                                    color = Ide.colors.warning,
                                )
                            }
                        }
                    }

                    !bridge.supported -> {
                        Column(
                            Modifier.fillMaxSize().padding(20.dp),
                            verticalArrangement = Arrangement.Center,
                            horizontalAlignment = Alignment.CenterHorizontally,
                        ) {
                            Text("System WebView is not available on this device/platform.", style = MaterialTheme.typography.bodySmall)
                            if (fileActions.canOpenUrl) {
                                Chip(
                                    text = "Open in External Browser",
                                    modifier = Modifier.padding(top = 10.dp).clickable { fileActions.openUrl(activeTab.url) },
                                    fill = MaterialTheme.colorScheme.primaryContainer,
                                    textColor = MaterialTheme.colorScheme.onPrimaryContainer,
                                )
                            }
                        }
                    }

                    else -> {
                        key(activeTab.id) {
                            bridge.BrowserHost(
                                tabId = activeTab.id,
                                url = activeTab.url,
                                desktopMode = activeTab.desktopMode,
                                onControllerReady = { activeTab.controller = it },
                                onUrlChanged = { newUrl ->
                                    activeTab.url = newUrl
                                    addressInput = if (newUrl == BROWSER_START_URL) "" else newUrl
                                },
                                onTitleChanged = { title -> activeTab.title = title },
                                onProgressChanged = { pct -> activeTab.progress = pct },
                                onNavState = { back, fwd ->
                                    activeTab.canGoBack = back
                                    activeTab.canGoForward = fwd
                                },
                                onConsoleMessage = { lvl, msg, src, line ->
                                    sessions.appendConsole(activeTab, lvl, msg, src, line)
                                },
                                onExternalScheme = { ext ->
                                    activeTab.errorMessage = "Opened external link: $ext"
                                },
                                onError = { err -> activeTab.errorMessage = err },
                                modifier = Modifier.fillMaxSize(),
                            )
                        }
                    }
                }
            }

            // Collapsible JS Console Log drawer
            if (showConsole && activeTab != null) {
                Column(
                    Modifier.fillMaxWidth().height(140.dp)
                        .clip(RoundedCornerShape(Ca.radius.md))
                        .background(Ide.colors.consoleBg)
                        .border(1.dp, MaterialTheme.colorScheme.outlineVariant, RoundedCornerShape(Ca.radius.md))
                        .padding(8.dp),
                    verticalArrangement = Arrangement.spacedBy(4.dp),
                ) {
                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
                        Text("JS Console (${activeTab.consoleEntries.size})", style = MaterialTheme.typography.labelSmall, fontWeight = FontWeight.SemiBold)
                        Chip(text = "Clear", modifier = Modifier.clickable { activeTab.consoleEntries.clear() })
                    }
                    LazyColumn(Modifier.weight(1f).fillMaxWidth()) {
                        itemsIndexed(activeTab.consoleEntries) { _, entry ->
                            val color = when {
                                entry.level.equals("ERROR", ignoreCase = true) -> MaterialTheme.colorScheme.error
                                entry.level.equals("WARNING", ignoreCase = true) -> Ide.colors.warning
                                else -> MaterialTheme.colorScheme.onSurface
                            }
                            Text(
                                "[${entry.level}] ${entry.message}" + if (entry.source.isNotBlank()) " (${entry.source}:${entry.line})" else "",
                                style = Ide.type.codeSmall,
                                color = color,
                            )
                        }
                    }
                }
            }
        }
    }
}
