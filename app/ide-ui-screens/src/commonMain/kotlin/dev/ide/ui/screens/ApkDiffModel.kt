package dev.ide.ui.screens

import dev.ide.ui.backend.ApkAnalysisUi
import dev.ide.ui.backend.ApkEntryCategory
import kotlin.math.abs

enum class ApkDiffKind { ADDED, REMOVED, MODIFIED, UNCHANGED }

data class ApkDiffEntry(
    val path: String,
    val category: ApkEntryCategory,
    val baseBytes: Long,
    val targetBytes: Long,
    val deltaBytes: Long,
    val kind: ApkDiffKind,
)

data class ApkCategoryDelta(
    val category: ApkEntryCategory,
    val baseBytes: Long,
    val targetBytes: Long,
    val deltaBytes: Long,
)

data class ApkDexDelta(
    val name: String,
    val baseBytes: Long,
    val targetBytes: Long,
    val deltaBytes: Long,
    val baseMethods: Int,
    val targetMethods: Int,
    val deltaMethods: Int,
    val deltaClasses: Int,
)

data class ApkDiffResult(
    val baseName: String,
    val targetName: String,
    val baseFileBytes: Long,
    val targetFileBytes: Long,
    val fileDeltaBytes: Long,
    val baseUnpackedBytes: Long,
    val targetUnpackedBytes: Long,
    val unpackedDeltaBytes: Long,
    val addedCount: Int,
    val removedCount: Int,
    val modifiedCount: Int,
    val unchangedCount: Int,
    val categoryDeltas: List<ApkCategoryDelta>,
    val dexDeltas: List<ApkDexDelta>,
    val entries: List<ApkDiffEntry>,
)

/**
 * Pure Kotlin APK archive comparator: compares a baseline ("old") [ApkAnalysisUi] against a target
 * ("new") [ApkAnalysisUi] with zero backend changes, producing file/category/DEX/entry size deltas.
 */
internal fun diffApks(base: ApkAnalysisUi, target: ApkAnalysisUi): ApkDiffResult {
    val baseEntries = base.entries.associateBy { it.path }
    val targetEntries = target.entries.associateBy { it.path }
    val allPaths = LinkedHashSet<String>()
    allPaths.addAll(baseEntries.keys)
    allPaths.addAll(targetEntries.keys)

    var added = 0
    var removed = 0
    var modified = 0
    var unchanged = 0

    val entries = ArrayList<ApkDiffEntry>(allPaths.size)
    for (path in allPaths) {
        val b = baseEntries[path]
        val t = targetEntries[path]
        val bBytes = b?.uncompressedBytes ?: 0L
        val tBytes = t?.uncompressedBytes ?: 0L
        val delta = tBytes - bBytes
        val cat = t?.category ?: b!!.category
        val kind = when {
            b == null -> {
                added++
                ApkDiffKind.ADDED
            }
            t == null -> {
                removed++
                ApkDiffKind.REMOVED
            }
            delta != 0L || b.compressedBytes != t.compressedBytes -> {
                modified++
                ApkDiffKind.MODIFIED
            }
            else -> {
                unchanged++
                ApkDiffKind.UNCHANGED
            }
        }
        entries += ApkDiffEntry(path, cat, bBytes, tBytes, delta, kind)
    }

    val sortedEntries = entries.sortedWith(
        compareByDescending<ApkDiffEntry> { abs(it.deltaBytes) }
            .thenBy { if (it.kind == ApkDiffKind.UNCHANGED) 1 else 0 }
            .thenBy { it.path },
    )

    val baseCats = base.categories.associateBy { it.category }
    val targetCats = target.categories.associateBy { it.category }
    val categoryDeltas = ApkEntryCategory.entries.mapNotNull { cat ->
        val bBytes = baseCats[cat]?.uncompressedBytes ?: 0L
        val tBytes = targetCats[cat]?.uncompressedBytes ?: 0L
        if (bBytes == 0L && tBytes == 0L) null
        else ApkCategoryDelta(cat, bBytes, tBytes, tBytes - bBytes)
    }.sortedByDescending { abs(it.deltaBytes) }

    val baseDex = base.dexFiles.associateBy { it.name }
    val targetDex = target.dexFiles.associateBy { it.name }
    val dexNames = LinkedHashSet<String>()
    dexNames.addAll(baseDex.keys)
    dexNames.addAll(targetDex.keys)
    val dexDeltas = dexNames.sortedWith(compareBy<String> { if (it == "classes.dex") 0 else 1 }.thenBy { it })
        .map { name ->
            val b = baseDex[name]
            val t = targetDex[name]
            val bBytes = b?.sizeBytes ?: 0L
            val tBytes = t?.sizeBytes ?: 0L
            val bMethods = b?.methodCount ?: 0
            val tMethods = t?.methodCount ?: 0
            val bClasses = b?.classCount ?: 0
            val tClasses = t?.classCount ?: 0
            ApkDexDelta(
                name = name,
                baseBytes = bBytes,
                targetBytes = tBytes,
                deltaBytes = tBytes - bBytes,
                baseMethods = bMethods,
                targetMethods = tMethods,
                deltaMethods = tMethods - bMethods,
                deltaClasses = tClasses - bClasses,
            )
        }

    return ApkDiffResult(
        baseName = base.fileName,
        targetName = target.fileName,
        baseFileBytes = base.fileSizeBytes,
        targetFileBytes = target.fileSizeBytes,
        fileDeltaBytes = target.fileSizeBytes - base.fileSizeBytes,
        baseUnpackedBytes = base.totalUncompressedBytes,
        targetUnpackedBytes = target.totalUncompressedBytes,
        unpackedDeltaBytes = target.totalUncompressedBytes - base.totalUncompressedBytes,
        addedCount = added,
        removedCount = removed,
        modifiedCount = modified,
        unchangedCount = unchanged,
        categoryDeltas = categoryDeltas,
        dexDeltas = dexDeltas,
        entries = sortedEntries,
    )
}

internal fun formatSignedBytes(delta: Long): String {
    if (delta == 0L) return "0 B"
    val sign = if (delta > 0L) "+" else "-"
    val mag = abs(delta)
    val body = when {
        mag < 1024L -> "$mag B"
        mag < 1024L * 1024L -> "${mag / 1024}.${((mag % 1024) * 10) / 1024} KB"
        else -> "${mag / (1024 * 1024)}.${((mag % (1024 * 1024)) * 10) / (1024 * 1024)} MB"
    }
    return "$sign$body"
}

internal fun formatPercentDelta(baseBytes: Long, targetBytes: Long): String {
    val delta = targetBytes - baseBytes
    if (delta == 0L) return "0%"
    if (baseBytes <= 0L) return "new"
    val tenths = (delta * 1000L) / baseBytes
    val sign = if (tenths > 0L) "+" else "-"
    val mag = abs(tenths)
    return "$sign${mag / 10}.${mag % 10}%"
}
