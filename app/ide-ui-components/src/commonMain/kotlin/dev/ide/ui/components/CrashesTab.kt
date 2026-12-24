package dev.ide.ui.components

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
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import dev.ide.ui.backend.AppCrashKindUi
import dev.ide.ui.backend.AppCrashState
import dev.ide.ui.backend.AppCrashUi
import dev.ide.ui.backend.CrashFilter
import dev.ide.ui.backend.CrashStackFrameUi
import dev.ide.ui.backend.filterCrashes
import dev.ide.ui.backend.formatAllCrashesReport
import dev.ide.ui.backend.formatCrashAiPrompt
import dev.ide.ui.backend.formatCrashReport
import dev.ide.ui.clipForClipboard
import dev.ide.ui.icons.CaIcons
import dev.ide.ui.theme.Ca
import dev.ide.ui.theme.Ide
import kotlinx.coroutines.delay
import kotlin.time.Duration.Companion.milliseconds

/**
 * Slim live alert banner shown inside `BuildConsole` (when another tab is active) or above the editor (when
 * the console dock is collapsed) so a launch crash or runtime error is never missed.
 */
@Composable
fun CrashAlertBanner(
    crash: AppCrashUi,
    onViewCrash: () -> Unit,
    onDismiss: () -> Unit,
    modifier: Modifier = Modifier,
    onOpenLocation: (() -> Unit)? = null,
) {
    val accent = if (crash.kind.isFatal) MaterialTheme.colorScheme.error else Ide.colors.warning
    Row(
        modifier
            .fillMaxWidth()
            .background(accent.copy(alpha = 0.14f), RoundedCornerShape(Ca.radius.md))
            .border(1.dp, accent.copy(alpha = 0.45f), RoundedCornerShape(Ca.radius.md))
            .clickable(onClick = onViewCrash)
            .padding(horizontal = 10.dp, vertical = 7.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Icon(
            if (crash.kind.isFatal) CaIcons.error else CaIcons.warning,
            contentDescription = null,
            modifier = Modifier.size(16.dp),
            tint = accent,
        )
        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(1.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                Chip(
                    text = crash.kind.label,
                    fill = accent.copy(alpha = 0.22f),
                    textColor = accent,
                )
                Text(
                    text = crash.shortExceptionName,
                    color = MaterialTheme.colorScheme.onSurface,
                    style = MaterialTheme.typography.bodySmall,
                    fontWeight = FontWeight.SemiBold,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
            val sub = buildString {
                if (crash.shortLocation != null) append(crash.shortLocation)
                if (crash.message.isNotBlank()) {
                    if (isNotEmpty()) append(" • ")
                    append(crash.message.replace('\n', ' '))
                }
            }.ifBlank { crash.packageName.ifBlank { "Tap to inspect stack trace" } }
            Text(
                text = sub,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                style = MaterialTheme.typography.labelSmall,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
        if (onOpenLocation != null) {
            BannerActionPill("Open", accent, onOpenLocation)
        }
        BannerActionPill("View", MaterialTheme.colorScheme.primary, onViewCrash)
        IconButtonCa(
            CaIcons.close,
            "Dismiss crash banner",
            onClick = onDismiss,
            boxSize = 24,
            iconSize = 14,
            tint = MaterialTheme.colorScheme.onSurfaceVariant,
        )
    }
}

@Composable
private fun BannerActionPill(label: String, color: Color, onClick: () -> Unit) {
    Box(
        Modifier
            .clip(RoundedCornerShape(Ca.radius.pill))
            .background(color.copy(alpha = 0.16f))
            .clickable(onClick = onClick)
            .padding(horizontal = 8.dp, vertical = 4.dp),
    ) {
        Text(label, color = color, style = MaterialTheme.typography.labelSmall, fontWeight = FontWeight.SemiBold)
    }
}

/**
 * Dedicated Crashes & Runtime Errors console tab backed by persisted Zero-ADB records.
 */
@Composable
internal fun CrashesTab(
    crashState: AppCrashState,
    resolveSourcePath: (className: String?, fileName: String?) -> String?,
    onClear: () -> Unit,
    onOpenLocation: ((path: String, line: Int) -> Unit)? = null,
    onAskAiForCrash: ((prompt: String) -> Unit)? = null,
    onOpenR8Studio: (() -> Unit)? = null,
) {
    var filter by remember { mutableStateOf(CrashFilter.All) }
    var expandedId by remember { mutableStateOf<String?>(null) }
    val filtered = remember(crashState.crashes, filter) {
        filterCrashes(crashState.crashes, filter)
    }
    val activeExpandedId = expandedId ?: filtered.firstOrNull()?.id

    Column(Modifier.fillMaxSize()) {
        Row(
            Modifier.fillMaxWidth().padding(vertical = 6.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            Row(
                Modifier.weight(1f).horizontalScroll(rememberScrollState()),
                horizontalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                CrashFilter.entries.forEach { f ->
                    val count = if (f == CrashFilter.All) crashState.crashes.size
                    else filterCrashes(crashState.crashes, f).size
                    if (f == CrashFilter.All || count > 0 || filter == f) {
                        val selected = filter == f
                        val chipBg = if (selected) MaterialTheme.colorScheme.primary.copy(alpha = 0.16f)
                        else MaterialTheme.colorScheme.surfaceContainerHigh
                        val chipFg = if (selected) MaterialTheme.colorScheme.primary
                        else MaterialTheme.colorScheme.onSurfaceVariant
                        Box(
                            Modifier
                                .clip(RoundedCornerShape(Ca.radius.pill))
                                .background(chipBg)
                                .clickable { filter = f }
                                .padding(horizontal = 9.dp, vertical = 4.dp),
                        ) {
                            Text(
                                "${f.label} ($count)",
                                color = chipFg,
                                style = MaterialTheme.typography.labelSmall,
                                fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Medium,
                                maxLines = 1,
                            )
                        }
                    }
                }
            }
            if (crashState.crashes.isNotEmpty()) {
                CrashCopyButton(
                    label = "Copy All",
                    provide = { formatAllCrashesReport(crashState.crashes) },
                    boxSize = 30,
                )
                IconButtonCa(
                    CaIcons.trash,
                    "Clear crash history",
                    onClick = onClear,
                    boxSize = 30,
                    iconSize = 16,
                    tint = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }

        if (filtered.isEmpty()) {
            Box(
                Modifier
                    .weight(1f)
                    .fillMaxWidth()
                    .background(Ide.colors.consoleBg, RoundedCornerShape(Ca.radius.md))
                    .border(1.dp, MaterialTheme.colorScheme.outlineVariant, RoundedCornerShape(Ca.radius.md))
                    .padding(16.dp),
                contentAlignment = Alignment.Center,
            ) {
                Text(
                    text = if (crashState.crashes.isEmpty()) {
                        "No crashes or runtime errors captured yet.\nLaunch crashes, uncaught exceptions, ANRs / native exits (API 30+), and grouped System.err traces appear here automatically — no ADB needed."
                    } else {
                        "No crashes match this filter."
                    },
                    color = MaterialTheme.colorScheme.outline,
                    style = MaterialTheme.typography.bodySmall,
                )
            }
        } else {
            LazyColumn(
                Modifier.weight(1f).fillMaxWidth(),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                itemsIndexed(filtered, key = { _, item -> item.id }) { _, crash ->
                    CrashCard(
                        crash = crash,
                        expanded = activeExpandedId == crash.id,
                        onToggle = { expandedId = if (activeExpandedId == crash.id) "" else crash.id },
                        resolveSourcePath = resolveSourcePath,
                        onOpenLocation = onOpenLocation,
                        onAskAiForCrash = onAskAiForCrash,
                        onOpenR8Studio = onOpenR8Studio,
                    )
                }
            }
        }
    }
}

@Composable
private fun CrashCard(
    crash: AppCrashUi,
    expanded: Boolean,
    onToggle: () -> Unit,
    resolveSourcePath: (className: String?, fileName: String?) -> String?,
    onOpenLocation: ((path: String, line: Int) -> Unit)?,
    onAskAiForCrash: ((prompt: String) -> Unit)?,
    onOpenR8Studio: (() -> Unit)?,
) {
    val accent = when (crash.kind) {
        AppCrashKindUi.NON_FATAL -> Ide.colors.warning
        AppCrashKindUi.OOM -> Ide.colors.warning
        else -> MaterialTheme.colorScheme.error
    }
    var showRaw by remember(crash.id) { mutableStateOf(crash.frames.isEmpty()) }
    var showBreadcrumbs by remember(crash.id) { mutableStateOf(false) }

    val topPath = remember(crash.id, crash.topProjectFrame) {
        val f = crash.topProjectFrame ?: return@remember null
        resolveSourcePath(f.className, f.fileName)
    }

    Column(
        Modifier
            .fillMaxWidth()
            .background(Ide.colors.consoleBg, RoundedCornerShape(Ca.radius.md))
            .border(1.dp, accent.copy(alpha = if (expanded) 0.55f else 0.25f), RoundedCornerShape(Ca.radius.md))
            .padding(10.dp),
        verticalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        Row(
            Modifier.fillMaxWidth().clickable(onClick = onToggle),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            Chip(crash.kind.label, fill = accent.copy(alpha = 0.18f), textColor = accent)
            if (crash.fromExitInfo) {
                Chip(
                    "ExitInfo",
                    fill = MaterialTheme.colorScheme.surfaceContainerHigh,
                    textColor = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            Text(
                crash.shortExceptionName,
                color = MaterialTheme.colorScheme.onSurface,
                style = MaterialTheme.typography.bodyMedium,
                fontWeight = FontWeight.SemiBold,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.weight(1f),
            )
            if (crash.timeLabel.isNotBlank()) {
                Text(crash.timeLabel, color = MaterialTheme.colorScheme.outline, style = MaterialTheme.typography.labelSmall)
            }
            Icon(
                if (expanded) CaIcons.chevronUp else CaIcons.chevronDown,
                contentDescription = null,
                modifier = Modifier.size(16.dp),
                tint = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }

        if (crash.message.isNotBlank()) {
            SelectionContainer {
                Text(
                    crash.message,
                    color = accent,
                    style = Ide.type.codeSmall,
                    maxLines = if (expanded) 8 else 2,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }

        val meta = buildList {
            if (crash.shortLocation != null) add(crash.shortLocation!!)
            if (crash.activity.isNotBlank()) add(crash.activity.substringAfterLast('.'))
            if (crash.thread.isNotBlank()) add("thread: ${crash.thread}")
            if (crash.pid > 0) add("pid ${crash.pid}")
            if (crash.sdkInt > 0) add("API ${crash.sdkInt}")
            if (crash.device.isNotBlank()) add(crash.device)
        }
        if (meta.isNotEmpty()) {
            Text(
                meta.joinToString(" • "),
                color = MaterialTheme.colorScheme.outline,
                style = MaterialTheme.typography.labelSmall,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
            )
        }

        if (expanded) {
            // One-tap actions row
            Row(
                Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                val topFrame = crash.topProjectFrame
                if (topPath != null && topFrame != null && onOpenLocation != null) {
                    ActionPill(
                        label = "Open ${crash.shortLocation ?: "Line"}",
                        icon = CaIcons.code,
                        tint = MaterialTheme.colorScheme.primary,
                    ) { onOpenLocation(topPath, topFrame.lineNumber.coerceAtLeast(1)) }
                }
                CrashCopyButton(
                    label = "Copy",
                    provide = { formatCrashReport(crash) },
                    boxSize = 28,
                )
                if (onAskAiForCrash != null) {
                    ActionPill(
                        label = "Ask AI Fix",
                        icon = CaIcons.sparkle,
                        tint = Ide.colors.warning,
                    ) { onAskAiForCrash(formatCrashAiPrompt(crash)) }
                }
                if (onOpenR8Studio != null) {
                    ActionPill(
                        label = "R8 Retrace",
                        icon = CaIcons.refresh,
                        tint = MaterialTheme.colorScheme.onSurfaceVariant,
                    ) { onOpenR8Studio() }
                }
                if (crash.frames.isNotEmpty()) {
                    ActionPill(
                        label = if (showRaw) "Frames" else "Raw Trace",
                        icon = CaIcons.docText,
                        tint = MaterialTheme.colorScheme.onSurfaceVariant,
                    ) { showRaw = !showRaw }
                }
                if (crash.breadcrumbs.isNotEmpty()) {
                    ActionPill(
                        label = "Breadcrumbs (${crash.breadcrumbs.size})",
                        icon = CaIcons.logs,
                        tint = MaterialTheme.colorScheme.onSurfaceVariant,
                    ) { showBreadcrumbs = !showBreadcrumbs }
                }
            }

            if (showRaw || crash.frames.isEmpty()) {
                Box(
                    Modifier
                        .fillMaxWidth()
                        .background(MaterialTheme.colorScheme.surfaceContainerLowest, RoundedCornerShape(Ca.radius.sm))
                        .padding(8.dp)
                        .horizontalScroll(rememberScrollState()),
                ) {
                    SelectionContainer {
                        Text(
                            crash.stackTrace.ifBlank { "(No stack trace captured)" },
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            style = Ide.type.codeSmall,
                            softWrap = false,
                        )
                    }
                }
            } else {
                Column(
                    Modifier
                        .fillMaxWidth()
                        .background(MaterialTheme.colorScheme.surfaceContainerLowest, RoundedCornerShape(Ca.radius.sm))
                        .padding(6.dp),
                    verticalArrangement = Arrangement.spacedBy(2.dp),
                ) {
                    crash.frames.forEach { frame ->
                        StackFrameRow(
                            frame = frame,
                            resolvedPath = remember(crash.id, frame.raw) {
                                if (frame.fileName != null) resolveSourcePath(frame.className, frame.fileName) else null
                            },
                            onOpenLocation = onOpenLocation,
                        )
                    }
                }
            }

            if (showBreadcrumbs && crash.breadcrumbs.isNotEmpty()) {
                Column(
                    Modifier
                        .fillMaxWidth()
                        .background(MaterialTheme.colorScheme.surfaceContainerLowest, RoundedCornerShape(Ca.radius.sm))
                        .padding(8.dp)
                        .horizontalScroll(rememberScrollState()),
                    verticalArrangement = Arrangement.spacedBy(2.dp),
                ) {
                    Text(
                        "Last ${crash.breadcrumbs.size} log events before crash",
                        color = MaterialTheme.colorScheme.outline,
                        style = MaterialTheme.typography.labelSmall,
                        fontWeight = FontWeight.SemiBold,
                    )
                    crash.breadcrumbs.forEach { line ->
                        SelectionContainer {
                            Text(
                                line,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                style = Ide.type.codeSmall,
                                softWrap = false,
                            )
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun StackFrameRow(
    frame: CrashStackFrameUi,
    resolvedPath: String?,
    onOpenLocation: ((path: String, line: Int) -> Unit)?,
) {
    val clickable = resolvedPath != null && onOpenLocation != null
    val fg = when {
        clickable && frame.isProjectHint -> MaterialTheme.colorScheme.primary
        frame.isProjectHint -> MaterialTheme.colorScheme.onSurface
        else -> MaterialTheme.colorScheme.outline
    }
    Row(
        Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(4.dp))
            .then(
                if (clickable) Modifier.clickable {
                    onOpenLocation!!(resolvedPath!!, frame.lineNumber.coerceAtLeast(1))
                } else Modifier,
            )
            .padding(horizontal = 6.dp, vertical = 3.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        val loc = frame.fileName?.let { f -> if (frame.lineNumber > 0) "$f:${frame.lineNumber}" else f }
        Text(
            text = buildString {
                val cls = frame.className
                val mth = frame.methodName
                if (cls != null && mth != null) {
                    append(cls.substringAfterLast('.'))
                    append('.')
                    append(mth)
                } else {
                    append(frame.raw)
                }
            },
            color = fg,
            style = Ide.type.codeSmall,
            fontWeight = if (frame.isProjectHint) FontWeight.SemiBold else FontWeight.Normal,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.weight(1f),
        )
        if (loc != null) {
            Text(
                loc,
                color = if (clickable) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.outline,
                style = MaterialTheme.typography.labelSmall,
                maxLines = 1,
            )
        }
    }
}

@Composable
private fun ActionPill(
    label: String,
    icon: androidx.compose.ui.graphics.vector.ImageVector,
    tint: Color,
    onClick: () -> Unit,
) {
    Row(
        Modifier
            .clip(RoundedCornerShape(Ca.radius.pill))
            .background(tint.copy(alpha = 0.14f))
            .clickable(onClick = onClick)
            .padding(horizontal = 9.dp, vertical = 4.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(4.dp),
    ) {
        Icon(icon, contentDescription = null, modifier = Modifier.size(13.dp), tint = tint)
        Text(label, color = tint, style = MaterialTheme.typography.labelSmall, fontWeight = FontWeight.SemiBold, maxLines = 1)
    }
}

@Composable
private fun CrashCopyButton(label: String, provide: () -> String, boxSize: Int) {
    val clipboard = LocalClipboardManager.current
    var copied by remember { mutableStateOf(false) }
    LaunchedEffect(copied) {
        if (copied) {
            delay(1500.milliseconds)
            copied = false
        }
    }
    Row(
        Modifier
            .clip(RoundedCornerShape(Ca.radius.pill))
            .background(
                if (copied) Ide.colors.run.copy(alpha = 0.16f)
                else MaterialTheme.colorScheme.surfaceContainerHigh,
            )
            .clickable {
                clipboard.setText(AnnotatedString(clipForClipboard(provide())))
                copied = true
            }
            .padding(horizontal = 8.dp, vertical = 4.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(4.dp),
    ) {
        Icon(
            if (copied) CaIcons.check else CaIcons.copy,
            contentDescription = label,
            modifier = Modifier.size(13.dp),
            tint = if (copied) Ide.colors.run else MaterialTheme.colorScheme.onSurfaceVariant,
        )
        Text(
            if (copied) "Copied" else label,
            color = if (copied) Ide.colors.run else MaterialTheme.colorScheme.onSurfaceVariant,
            style = MaterialTheme.typography.labelSmall,
            fontWeight = FontWeight.Medium,
            maxLines = 1,
        )
    }
}
