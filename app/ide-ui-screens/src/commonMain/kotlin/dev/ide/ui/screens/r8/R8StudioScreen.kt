package dev.ide.ui.screens.r8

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
import androidx.compose.foundation.lazy.items
import dev.ide.ui.itemsKeyed
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import dev.ide.ui.LtrContent
import dev.ide.ui.backend.IdeBackend
import dev.ide.ui.backend.TreeNode
import dev.ide.ui.backend.TreeViewMode
import dev.ide.ui.backend.UiTextEdit
import dev.ide.ui.components.ExpressiveScaffold
import dev.ide.ui.components.IconButtonCa
import dev.ide.ui.ext.EditorPreviewContext
import dev.ide.ui.ext.EditorPreviewContribution
import dev.ide.ui.ext.UiContributionScope
import dev.ide.ui.ext.UiPlugin
import dev.ide.ui.icons.CaIcons
import dev.ide.ui.theme.Ide
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * Contributes the **R8 / ProGuard Keep-Rule Assistant** as an [EditorPreviewContribution] for
 * `.pro` rule files (Code / Design / Split views), paired with the standalone Retrace & Rules Studio.
 */
object R8RulesUiPlugin : UiPlugin {
    override val id: String = "ide-r8-studio"

    override fun contributeUi(scope: UiContributionScope) {
        scope.editorPreview(
            EditorPreviewContribution(
                id = "r8-keep-rules-assistant",
                title = "R8 Assistant",
                appliesTo = R8RetraceModel::isProguardRulesPath,
                fullScreen = true,
                content = { ctx ->
                    KeepRulesAssistantPane(
                        rulesText = ctx.text,
                        onUpdateRules = { updated ->
                            if (ctx.canEdit && updated != ctx.text) {
                                ctx.applyEdits(listOf(UiTextEdit(0, ctx.text.length, updated)))
                            }
                        },
                        statusMessage = null,
                        modifier = Modifier.fillMaxSize(),
                    )
                },
            ),
        )
    }
}

private enum class R8StudioTab(val label: String) {
    Retrace("Crash Retrace"),
    KeepRules("Keep-Rule Assistant"),
}

@Composable
fun R8StudioScreen(
    backend: IdeBackend,
    onBack: () -> Unit,
) {
    val scope = rememberCoroutineScope()
    var tab by remember { mutableStateOf(R8StudioTab.Retrace) }
    var mappingFiles by remember { mutableStateOf<List<String>>(emptyList()) }
    var rulesFiles by remember { mutableStateOf<List<String>>(emptyList()) }
    var selectedMappingPath by remember { mutableStateOf<String?>(null) }
    var selectedRulesPath by remember { mutableStateOf<String?>(null) }
    var mappingText by remember { mutableStateOf("") }
    var rulesText by remember { mutableStateOf("") }
    var stackTrace by remember { mutableStateOf("") }
    var statusMessage by remember { mutableStateOf<String?>(null) }

    suspend fun discoverFiles() {
        val (maps, rules) = withContext(Dispatchers.Default) {
            val foundMaps = LinkedHashSet<String>()
            val foundRules = LinkedHashSet<String>()
            fun walk(node: TreeNode) {
                val p = node.filePath
                if (p != null) {
                    if (R8RetraceModel.isMappingPath(p)) foundMaps += p
                    if (R8RetraceModel.isProguardRulesPath(p)) foundRules += p
                }
                for (c in node.children) walk(c)
            }
            walk(backend.files.fileTree(TreeViewMode.Project))
            walk(backend.files.fileTree(TreeViewMode.AllFiles))
            foundMaps.toList().sorted() to foundRules.toList().sorted()
        }
        mappingFiles = maps
        rulesFiles = rules
        if (selectedMappingPath == null && maps.isNotEmpty()) {
            val first = maps.first()
            selectedMappingPath = first
            mappingText = withContext(Dispatchers.Default) { runCatching { backend.files.readFile(first) }.getOrDefault("") }
        }
        if (selectedRulesPath == null && rules.isNotEmpty()) {
            val first = rules.first()
            selectedRulesPath = first
            rulesText = withContext(Dispatchers.Default) { runCatching { backend.files.readFile(first) }.getOrDefault("") }
        }
    }

    LaunchedEffect(Unit) { discoverFiles() }

    ExpressiveScaffold(
        title = "R8 & ProGuard Studio",
        onBack = onBack,
        actions = {
            IconButtonCa(CaIcons.refresh, "Refresh workspace mapping & rule files", onClick = { scope.launch { discoverFiles() } })
        },
    ) { pad ->
        Column(modifier = Modifier.fillMaxSize().padding(pad).background(MaterialTheme.colorScheme.background)) {
            Row(
                modifier = Modifier.fillMaxWidth().background(MaterialTheme.colorScheme.surfaceContainerLow).padding(horizontal = 12.dp, vertical = 8.dp),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                for (t in R8StudioTab.entries) {
                    R8Pill(t.label, selected = tab == t) { tab = t }
                }
            }

            when (tab) {
                R8StudioTab.Retrace -> RetraceTabPane(
                    mappingFiles = mappingFiles,
                    selectedMappingPath = selectedMappingPath,
                    onSelectMapping = { path ->
                        selectedMappingPath = path
                        scope.launch {
                            mappingText = withContext(Dispatchers.Default) { runCatching { backend.files.readFile(path) }.getOrDefault("") }
                        }
                    },
                    mappingText = mappingText,
                    onMappingTextChange = { mappingText = it },
                    stackTrace = stackTrace,
                    onStackTraceChange = { stackTrace = it },
                )
                R8StudioTab.KeepRules -> Column(Modifier.fillMaxSize()) {
                    if (rulesFiles.isNotEmpty()) {
                        var menuOpen by remember { mutableStateOf(false) }
                        Row(
                            modifier = Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 6.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.SpaceBetween,
                        ) {
                            Box {
                                R8Pill(selectedRulesPath?.substringAfterLast('/') ?: "Select rules file", selected = false) { menuOpen = true }
                                DropdownMenu(expanded = menuOpen, onDismissRequest = { menuOpen = false }) {
                                    for (path in rulesFiles) {
                                        DropdownMenuItem(
                                            text = { Text(path.substringAfterLast('/')) },
                                            onClick = {
                                                menuOpen = false
                                                selectedRulesPath = path
                                                scope.launch {
                                                    rulesText = withContext(Dispatchers.Default) { runCatching { backend.files.readFile(path) }.getOrDefault("") }
                                                }
                                            },
                                        )
                                    }
                                }
                            }
                            Button(
                                onClick = {
                                    val path = selectedRulesPath ?: return@Button
                                    scope.launch {
                                        runCatching { backend.editor.saveFile(path, rulesText) }
                                            .onSuccess { statusMessage = "Saved ${path.substringAfterLast('/')}" }
                                            .onFailure { statusMessage = "Save failed: ${it.message}" }
                                    }
                                },
                                enabled = selectedRulesPath != null,
                            ) {
                                Text("Save")
                            }
                        }
                    }
                    KeepRulesAssistantPane(
                        rulesText = rulesText,
                        onUpdateRules = { rulesText = it },
                        statusMessage = statusMessage,
                        modifier = Modifier.fillMaxSize(),
                    )
                }
            }
        }
    }
}

@Composable
private fun RetraceTabPane(
    mappingFiles: List<String>,
    selectedMappingPath: String?,
    onSelectMapping: (String) -> Unit,
    mappingText: String,
    onMappingTextChange: (String) -> Unit,
    stackTrace: String,
    onStackTraceChange: (String) -> Unit,
) {
    val clipboard = LocalClipboardManager.current
    val mapping = remember(mappingText) { R8RetraceModel.parseMapping(mappingText) }
    val result = remember(stackTrace, mapping) { R8RetraceModel.retrace(stackTrace, mapping) }
    var menuOpen by remember { mutableStateOf(false) }

    Column(
        modifier = Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(12.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween,
        ) {
            Text(
                "Mapping (${mapping.classCount} classes loaded)",
                style = MaterialTheme.typography.labelLarge,
                fontWeight = FontWeight.SemiBold,
                color = MaterialTheme.colorScheme.primary,
            )
            if (mappingFiles.isNotEmpty()) {
                Box {
                    R8Pill(selectedMappingPath?.substringAfterLast('/') ?: "Load mapping.txt", selected = false) { menuOpen = true }
                    DropdownMenu(expanded = menuOpen, onDismissRequest = { menuOpen = false }) {
                        for (path in mappingFiles) {
                            DropdownMenuItem(
                                text = { Text(path.substringAfterLast('/', path)) },
                                onClick = {
                                    menuOpen = false
                                    onSelectMapping(path)
                                },
                            )
                        }
                    }
                }
            }
        }

        OutlinedTextField(
            value = mappingText,
            onValueChange = onMappingTextChange,
            label = { Text("ProGuard / R8 mapping.txt") },
            placeholder = { Text("com.example.Main -> a.b.a:\n    10:20:void onCreate(...):100:110 -> a") },
            minLines = 3,
            maxLines = 6,
            textStyle = MaterialTheme.typography.bodySmall.copy(fontFamily = FontFamily.Monospace),
            modifier = Modifier.fillMaxWidth(),
        )

        OutlinedTextField(
            value = stackTrace,
            onValueChange = onStackTraceChange,
            label = { Text("Obfuscated crash stacktrace") },
            placeholder = { Text("a.b.c: NullPointerException\n    at a.b.a.a(SourceFile:15)") },
            minLines = 4,
            maxLines = 8,
            textStyle = MaterialTheme.typography.bodySmall.copy(fontFamily = FontFamily.Monospace),
            modifier = Modifier.fillMaxWidth(),
        )

        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween,
        ) {
            Text(
                "Retraced Output (${result.matchedFrames}/${result.totalFrames} frames matched)",
                style = MaterialTheme.typography.labelLarge,
                fontWeight = FontWeight.SemiBold,
                color = if (result.matchedFrames > 0) Ide.colors.success else MaterialTheme.colorScheme.onSurfaceVariant,
            )
            R8Pill("Copy Output", selected = false) {
                clipboard.setText(AnnotatedString(result.retracedText))
            }
        }

        LtrContent {
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(10.dp))
                    .background(Ide.colors.consoleBg)
                    .horizontalScroll(rememberScrollState())
                    .padding(10.dp),
            ) {
                SelectionContainer {
                    Text(
                        text = result.retracedText.ifBlank { "Paste a mapping.txt and obfuscated stacktrace above to retrace." },
                        style = MaterialTheme.typography.bodySmall.copy(fontFamily = FontFamily.Monospace),
                        color = MaterialTheme.colorScheme.onSurface,
                    )
                }
            }
        }
    }
}

@Composable
private fun KeepRulesAssistantPane(
    rulesText: String,
    onUpdateRules: (String) -> Unit,
    statusMessage: String?,
    modifier: Modifier = Modifier,
) {
    val hints = remember(rulesText) { R8RetraceModel.analyzeRules(rulesText) }
    LazyColumn(
        modifier = modifier.padding(12.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        if (!statusMessage.isNullOrBlank()) {
            item {
                Text(statusMessage, style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.primary)
            }
        }

        item {
            Text("Rule Health Checks", style = MaterialTheme.typography.labelLarge, fontWeight = FontWeight.SemiBold, color = MaterialTheme.colorScheme.primary)
        }
        items(hints) { hint ->
            val tint = if (hint.isWarning) Ide.colors.warning else Ide.colors.success
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(8.dp))
                    .background(tint.copy(alpha = 0.08f))
                    .border(1.dp, tint.copy(alpha = 0.35f), RoundedCornerShape(8.dp))
                    .padding(10.dp),
                verticalArrangement = Arrangement.spacedBy(2.dp),
            ) {
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    Icon(if (hint.isWarning) CaIcons.warning else CaIcons.check, null, Modifier.size(15.dp), tint = tint)
                    Text(hint.title, style = MaterialTheme.typography.labelMedium, fontWeight = FontWeight.SemiBold, color = tint)
                }
                Text(hint.detail, style = MaterialTheme.typography.bodySmall)
            }
        }

        item {
            Spacer(Modifier.height(4.dp))
            Text("One-Tap Keep-Rule Presets", style = MaterialTheme.typography.labelLarge, fontWeight = FontWeight.SemiBold, color = MaterialTheme.colorScheme.primary)
        }
        itemsKeyed(R8RetraceModel.PRESETS, key = { it.id }) { preset ->
            val alreadyPresent = preset.rules.lines().drop(1).firstOrNull()?.trim()?.let { it in rulesText } == true
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(10.dp))
                    .background(MaterialTheme.colorScheme.surfaceContainerLow)
                    .padding(10.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Column(Modifier.weight(1f)) {
                    Text(preset.title, style = MaterialTheme.typography.bodySmall, fontWeight = FontWeight.SemiBold)
                    Text(preset.description, style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
                R8Pill(if (alreadyPresent) "Added ✓" else "+ Insert", selected = alreadyPresent) {
                    if (!alreadyPresent) {
                        val sep = if (rulesText.isBlank() || rulesText.endsWith("\n\n")) "" else if (rulesText.endsWith("\n")) "\n" else "\n\n"
                        onUpdateRules(rulesText + sep + preset.rules + "\n")
                    }
                }
            }
        }

        item {
            Spacer(Modifier.height(4.dp))
            OutlinedTextField(
                value = rulesText,
                onValueChange = onUpdateRules,
                label = { Text("proguard-rules.pro") },
                minLines = 6,
                maxLines = 14,
                textStyle = MaterialTheme.typography.bodySmall.copy(fontFamily = FontFamily.Monospace),
                modifier = Modifier.fillMaxWidth(),
            )
        }
    }
}

@Composable
private fun R8Pill(
    text: String,
    selected: Boolean,
    onClick: () -> Unit,
) {
    val fill = if (selected) MaterialTheme.colorScheme.primaryContainer else MaterialTheme.colorScheme.surfaceContainerHigh
    val fg = if (selected) MaterialTheme.colorScheme.onPrimaryContainer else MaterialTheme.colorScheme.onSurfaceVariant
    Box(
        modifier = Modifier
            .clip(RoundedCornerShape(999.dp))
            .background(fill)
            .clickable(onClick = onClick)
            .padding(horizontal = 10.dp, vertical = 5.dp),
    ) {
        Text(text, color = fg, style = MaterialTheme.typography.labelSmall, maxLines = 1, overflow = TextOverflow.Ellipsis)
    }
}
