package dev.ide.ui.screens.translations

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
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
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
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import dev.ide.ui.backend.IdeBackend
import dev.ide.ui.backend.NodeKind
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
 * Contributes the Android Studio-style **Resource Translations Editor** (`res/values-<lang>/strings.xml`)
 * both as an [EditorPreviewContribution] (Code / Design / Split on any `strings.xml`) and as a
 * standalone multi-locale matrix screen.
 */
object TranslationsUiPlugin : UiPlugin {
    override val id: String = "ide-translations-editor"

    override fun contributeUi(scope: UiContributionScope) {
        scope.editorPreview(
            EditorPreviewContribution(
                id = "translations-editor",
                title = "Translations",
                appliesTo = TranslationsCodec::isStringsXmlPath,
                fullScreen = true,
                content = { ctx -> TranslationsPreviewPane(ctx) },
            ),
        )
    }
}

private val COMMON_LOCALES = listOf(
    "hi" to "Hindi (hi)",
    "es" to "Spanish (es)",
    "fr" to "French (fr)",
    "de" to "German (de)",
    "pt-rBR" to "Portuguese BR (pt-rBR)",
    "ja" to "Japanese (ja)",
    "zh" to "Chinese (zh)",
    "ar" to "Arabic (ar)",
    "in" to "Indonesian (in)",
    "ru" to "Russian (ru)",
)

@Composable
fun TranslationsPreviewPane(ctx: EditorPreviewContext) {
    TranslationsStudioBody(
        backend = ctx.backend,
        focusedPath = ctx.path,
        liveOverridePath = ctx.path,
        liveOverrideText = ctx.text,
        onEditActiveBuffer = { updatedXml ->
            if (ctx.canEdit && updatedXml != ctx.text) {
                ctx.applyEdits(listOf(UiTextEdit(0, ctx.text.length, updatedXml)))
            }
        },
        modifier = Modifier.fillMaxSize(),
    )
}

@Composable
fun TranslationsScreen(
    backend: IdeBackend,
    onBack: () -> Unit,
) {
    ExpressiveScaffold(
        title = "Translations Editor",
        onBack = onBack,
    ) { pad ->
        TranslationsStudioBody(
            backend = backend,
            focusedPath = null,
            liveOverridePath = null,
            liveOverrideText = null,
            onEditActiveBuffer = null,
            modifier = Modifier.fillMaxSize().padding(pad),
        )
    }
}

@Composable
private fun TranslationsStudioBody(
    backend: IdeBackend,
    focusedPath: String?,
    liveOverridePath: String?,
    liveOverrideText: String?,
    onEditActiveBuffer: ((String) -> Unit)?,
    modifier: Modifier = Modifier,
) {
    val scope = rememberCoroutineScope()
    var loading by remember { mutableStateOf(true) }
    var files by remember { mutableStateOf<List<TranslationFileInput>>(emptyList()) }
    var search by remember { mutableStateOf("") }
    var onlyMissing by remember { mutableStateOf(false) }
    var statusMessage by remember { mutableStateOf<String?>(null) }

    var editingTarget by remember { mutableStateOf<Pair<TranslationRow, String>?>(null) }
    var addKeyOpen by remember { mutableStateOf(false) }
    var addLocaleOpen by remember { mutableStateOf(false) }

    suspend fun reloadFiles() {
        loading = true
        val loaded = withContext(Dispatchers.Default) {
            val found = LinkedHashMap<String, TranslationFileInput>()
            fun visit(node: TreeNode, currentModule: String) {
                val modName = if (node.kind == NodeKind.Module) node.name else currentModule
                val path = node.filePath
                if (path != null && TranslationsCodec.isStringsXmlPath(path)) {
                    val content = if (path == liveOverridePath && liveOverrideText != null) {
                        liveOverrideText
                    } else {
                        runCatching { backend.files.readFile(path) }.getOrNull() ?: ""
                    }
                    found[path] = TranslationFileInput(
                        path = path,
                        moduleName = modName.ifBlank { backend.files.moduleNameForFile(path) ?: "app" },
                        locale = TranslationsCodec.localeLabel(path),
                        content = content,
                    )
                }
                for (child in node.children) visit(child, modName)
            }
            visit(backend.files.fileTree(TreeViewMode.Project), "")
            visit(backend.files.fileTree(TreeViewMode.AllFiles), "")
            if (focusedPath != null && TranslationsCodec.isStringsXmlPath(focusedPath) && focusedPath !in found) {
                val content = liveOverrideText ?: runCatching { backend.files.readFile(focusedPath) }.getOrNull().orEmpty()
                found[focusedPath] = TranslationFileInput(
                    path = focusedPath,
                    moduleName = backend.files.moduleNameForFile(focusedPath) ?: "app",
                    locale = TranslationsCodec.localeLabel(focusedPath),
                    content = content,
                )
            }
            // If focused on a file inside a module's res/ folder, scope to that res folder's files.
            val targetResDir = focusedPath?.let { TranslationsCodec.resDirOf(it) }
            val allList = found.values.toList()
            if (targetResDir != null) {
                allList.filter { TranslationsCodec.resDirOf(it.path) == targetResDir }.ifEmpty { allList }
            } else {
                allList
            }
        }
        files = loaded
        loading = false
    }

    LaunchedEffect(focusedPath, liveOverrideText) {
        reloadFiles()
    }

    val matrix = remember(files) { TranslationsCodec.buildMatrix(files) }
    val filteredRows = remember(matrix, search, onlyMissing) {
        val q = search.trim()
        matrix.rows.filter { row ->
            val matchesFilter = !onlyMissing || row.missingLocales.isNotEmpty()
            val matchesSearch = q.isEmpty() ||
                row.key.contains(q, ignoreCase = true) ||
                row.cells.values.any { it.value?.contains(q, ignoreCase = true) == true }
            matchesFilter && matchesSearch
        }
    }

    fun updateTranslation(filePath: String, key: String, newValue: String) {
        val targetFile = files.firstOrNull { it.path == filePath } ?: return
        val updatedXml = TranslationsCodec.upsertString(targetFile.content, key, newValue)
        files = files.map { if (it.path == filePath) it.copy(content = updatedXml) else it }
        if (filePath == liveOverridePath && onEditActiveBuffer != null) {
            onEditActiveBuffer(updatedXml)
        } else {
            scope.launch {
                runCatching { backend.editor.saveFile(filePath, updatedXml) }
                    .onSuccess { statusMessage = "Saved $key (${targetFile.locale})" }
                    .onFailure { statusMessage = "Failed to save ${targetFile.locale}: ${it.message}" }
            }
        }
    }

    fun createLocale(code: String) {
        val clean = code.trim().removePrefix("values-")
        if (clean.isBlank()) return
        val defaultFile = files.firstOrNull { it.locale == "Default" } ?: files.firstOrNull() ?: return
        val resDir = TranslationsCodec.resDirOf(defaultFile.path) ?: return
        scope.launch {
            val dirName = "values-$clean"
            val folderPath = "$resDir/$dirName"
            val createdDir = backend.files.createDirectory(resDir, dirName) ?: folderPath
            val starterXml = TranslationsCodec.newLocaleStringsXml(emptyList())
            val newPath = backend.files.createFile(createdDir, "strings.xml", starterXml)
            if (newPath != null) {
                statusMessage = "Created $dirName/strings.xml"
                reloadFiles()
            } else {
                statusMessage = "Could not create $dirName/strings.xml"
            }
        }
    }

    Column(modifier = modifier.background(MaterialTheme.colorScheme.background)) {
        // Toolbar & Actions
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .background(MaterialTheme.colorScheme.surfaceContainerLow)
                .padding(horizontal = 10.dp, vertical = 6.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            Box(
                modifier = Modifier
                    .weight(1f)
                    .clip(RoundedCornerShape(8.dp))
                    .background(MaterialTheme.colorScheme.surface)
                    .border(1.dp, MaterialTheme.colorScheme.outlineVariant, RoundedCornerShape(8.dp))
                    .padding(horizontal = 8.dp, vertical = 6.dp),
            ) {
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    Icon(CaIcons.search, null, Modifier.size(14.dp), tint = MaterialTheme.colorScheme.onSurfaceVariant)
                    BasicTextField(
                        value = search,
                        onValueChange = { search = it },
                        singleLine = true,
                        textStyle = MaterialTheme.typography.bodySmall.copy(color = MaterialTheme.colorScheme.onSurface),
                        cursorBrush = SolidColor(MaterialTheme.colorScheme.primary),
                        modifier = Modifier.fillMaxWidth(),
                        decorationBox = { inner ->
                            if (search.isEmpty()) {
                                Text("Filter keys or translations…", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                            }
                            inner()
                        },
                    )
                }
            }
            TranslationPill(
                text = if (onlyMissing) "Missing only" else "All (${matrix.rows.size})",
                selected = onlyMissing,
                onClick = { onlyMissing = !onlyMissing },
            )
            TranslationPill(
                text = "+ Key",
                selected = false,
                enabled = matrix.localePaths.isNotEmpty(),
                onClick = { addKeyOpen = true },
            )
            Box {
                TranslationPill(
                    text = "+ Locale",
                    selected = false,
                    enabled = files.isNotEmpty(),
                    onClick = { addLocaleOpen = true },
                )
                DropdownMenu(expanded = addLocaleOpen, onDismissRequest = { addLocaleOpen = false }) {
                    for ((code, label) in COMMON_LOCALES) {
                        val exists = code in matrix.locales
                        DropdownMenuItem(
                            text = { Text(if (exists) "$label ✓" else label) },
                            enabled = !exists,
                            onClick = {
                                addLocaleOpen = false
                                createLocale(code)
                            },
                        )
                    }
                }
            }
            IconButtonCa(CaIcons.refresh, "Reload strings.xml files", onClick = { scope.launch { reloadFiles() } })
        }

        // Locale Coverage Summary Bar
        if (matrix.coverages.isNotEmpty()) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .background(MaterialTheme.colorScheme.surface)
                    .horizontalScroll(rememberScrollState())
                    .padding(horizontal = 10.dp, vertical = 6.dp),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                for (cov in matrix.coverages) {
                    val complete = cov.translatedCount >= cov.translatableTotal
                    val tint = if (complete) Ide.colors.success else Ide.colors.warning
                    Box(
                        modifier = Modifier
                            .clip(RoundedCornerShape(8.dp))
                            .background(tint.copy(alpha = 0.12f))
                            .border(1.dp, tint.copy(alpha = 0.35f), RoundedCornerShape(8.dp))
                            .padding(horizontal = 8.dp, vertical = 4.dp),
                    ) {
                        Text(
                            text = "${cov.locale}: ${cov.translatedCount}/${cov.translatableTotal} (${cov.percent}%)",
                            style = MaterialTheme.typography.labelSmall,
                            color = tint,
                            fontWeight = FontWeight.Medium,
                        )
                    }
                }
            }
        }

        if (!statusMessage.isNullOrBlank()) {
            Text(
                text = statusMessage ?: "",
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.primary,
                modifier = Modifier.padding(horizontal = 12.dp, vertical = 2.dp),
            )
        }

        when {
            loading -> Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                CircularProgressIndicator(Modifier.size(28.dp))
            }
            files.isEmpty() -> Box(Modifier.fillMaxSize().padding(24.dp), contentAlignment = Alignment.Center) {
                Text(
                    "No res/values/strings.xml files found in this project.",
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            filteredRows.isEmpty() -> Box(Modifier.fillMaxSize().padding(24.dp), contentAlignment = Alignment.Center) {
                Text(
                    if (onlyMissing) "All keys are translated across every locale." else "No matching string keys.",
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            else -> LazyColumn(
                modifier = Modifier.fillMaxSize().padding(10.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                items(filteredRows, key = { it.key }) { row ->
                    TranslationKeyCard(
                        row = row,
                        locales = matrix.locales,
                        onEditLocale = { locale -> editingTarget = row to locale },
                    )
                }
            }
        }
    }

    editingTarget?.let { (row, locale) ->
        val cell = row.cells[locale]
        var draft by remember(row.key, locale) { mutableStateOf(cell?.value.orEmpty()) }
        AlertDialog(
            onDismissRequest = { editingTarget = null },
            title = { Text("${row.key} [$locale]") },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    if (locale != "Default" && !row.defaultValue.isNullOrBlank()) {
                        Text(
                            "Default: ${row.defaultValue}",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                    OutlinedTextField(
                        value = draft,
                        onValueChange = { draft = it },
                        label = { Text("Translation") },
                        modifier = Modifier.fillMaxWidth(),
                        minLines = 2,
                    )
                }
            },
            confirmButton = {
                Button(
                    onClick = {
                        val path = cell?.filePath ?: matrix.localePaths[locale]
                        if (path != null) updateTranslation(path, row.key, draft)
                        editingTarget = null
                    },
                ) { Text("Save") }
            },
            dismissButton = {
                TextButton(onClick = { editingTarget = null }) { Text("Cancel") }
            },
        )
    }

    if (addKeyOpen) {
        var keyName by remember { mutableStateOf("") }
        var keyValue by remember { mutableStateOf("") }
        AlertDialog(
            onDismissRequest = { addKeyOpen = false },
            title = { Text("Add String Resource") },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    OutlinedTextField(
                        value = keyName,
                        onValueChange = { keyName = it.replace(" ", "_") },
                        label = { Text("Resource key (snake_case)") },
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth(),
                    )
                    OutlinedTextField(
                        value = keyValue,
                        onValueChange = { keyValue = it },
                        label = { Text("Default value") },
                        modifier = Modifier.fillMaxWidth(),
                    )
                }
            },
            confirmButton = {
                Button(
                    enabled = keyName.isNotBlank(),
                    onClick = {
                        val targetPath = matrix.localePaths["Default"] ?: files.firstOrNull()?.path
                        if (targetPath != null) updateTranslation(targetPath, keyName.trim(), keyValue)
                        addKeyOpen = false
                    },
                ) { Text("Add") }
            },
            dismissButton = {
                TextButton(onClick = { addKeyOpen = false }) { Text("Cancel") }
            },
        )
    }
}

@Composable
private fun TranslationKeyCard(
    row: TranslationRow,
    locales: List<String>,
    onEditLocale: (String) -> Unit,
) {
    val hasMissing = row.missingLocales.isNotEmpty()
    val border = if (hasMissing) Ide.colors.warning.copy(alpha = 0.5f) else MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.5f)
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(10.dp))
            .border(1.dp, border, RoundedCornerShape(10.dp))
            .background(MaterialTheme.colorScheme.surfaceContainerLow)
            .padding(10.dp),
        verticalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Text(
                text = row.key,
                style = MaterialTheme.typography.bodySmall,
                fontFamily = FontFamily.Monospace,
                fontWeight = FontWeight.SemiBold,
                modifier = Modifier.weight(1f),
            )
            if (!row.translatable) {
                Text(
                    "translatable=false",
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            } else if (hasMissing) {
                Text(
                    "Missing: ${row.missingLocales.joinToString(", ")}",
                    style = MaterialTheme.typography.labelSmall,
                    color = Ide.colors.warning,
                )
            }
        }
        for (loc in locales) {
            val cell = row.cells[loc]
            val value = cell?.value
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(6.dp))
                    .background(MaterialTheme.colorScheme.surface)
                    .clickable { onEditLocale(loc) }
                    .padding(horizontal = 8.dp, vertical = 6.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Text(
                    text = loc,
                    style = MaterialTheme.typography.labelSmall,
                    fontWeight = FontWeight.SemiBold,
                    color = MaterialTheme.colorScheme.primary,
                    modifier = Modifier.width(64.dp),
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                Text(
                    text = value?.takeIf { it.isNotEmpty() } ?: if (row.translatable) "Tap to translate…" else "(not set)",
                    style = MaterialTheme.typography.bodySmall,
                    color = if (value.isNullOrBlank()) Ide.colors.warning else MaterialTheme.colorScheme.onSurface,
                    modifier = Modifier.weight(1f),
                )
            }
        }
    }
}

@Composable
private fun TranslationPill(
    text: String,
    selected: Boolean,
    enabled: Boolean = true,
    onClick: () -> Unit,
) {
    val fill = when {
        !enabled -> MaterialTheme.colorScheme.surfaceContainerLow
        selected -> MaterialTheme.colorScheme.primaryContainer
        else -> MaterialTheme.colorScheme.surfaceContainerHigh
    }
    val fg = when {
        !enabled -> MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.5f)
        selected -> MaterialTheme.colorScheme.onPrimaryContainer
        else -> MaterialTheme.colorScheme.onSurfaceVariant
    }
    Box(
        modifier = Modifier
            .clip(RoundedCornerShape(999.dp))
            .background(fill)
            .clickable(enabled = enabled, onClick = onClick)
            .padding(horizontal = 9.dp, vertical = 5.dp),
    ) {
        Text(text, color = fg, style = MaterialTheme.typography.labelSmall, maxLines = 1)
    }
}
