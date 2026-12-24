package dev.ide.ui.screens

import dev.ide.ui.backend.ApkAnalysisUi
import dev.ide.ui.backend.ApkCategorySummary
import dev.ide.ui.backend.ApkDexSummary
import dev.ide.ui.backend.ApkEntryCategory
import dev.ide.ui.backend.ApkEntryUi
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class ApkDiffModelTest {

    @Test
    fun computesAddedRemovedModifiedAndDexDeltas() {
        val oldApk = ApkAnalysisUi(
            filePath = "/tmp/old.apk",
            fileName = "old.apk",
            fileSizeBytes = 10_000L,
            totalUncompressedBytes = 12_000L,
            dexFiles = listOf(ApkDexSummary("classes.dex", 4_000L, 40, 200, 100, 500)),
            categories = listOf(
                ApkCategorySummary(ApkEntryCategory.DEX, 1, 4_000L, 2_000L),
                ApkCategorySummary(ApkEntryCategory.ASSETS, 1, 5_000L, 4_000L),
                ApkCategorySummary(ApkEntryCategory.RESOURCES, 1, 3_000L, 2_000L),
            ),
            entries = listOf(
                ApkEntryUi("classes.dex", ApkEntryCategory.DEX, 4_000L, 2_000L),
                ApkEntryUi("assets/old.bin", ApkEntryCategory.ASSETS, 5_000L, 4_000L),
                ApkEntryUi("res/raw/keep.txt", ApkEntryCategory.RESOURCES, 3_000L, 2_000L),
            ),
        )
        val newApk = ApkAnalysisUi(
            filePath = "/tmp/new.apk",
            fileName = "new.apk",
            fileSizeBytes = 11_500L,
            totalUncompressedBytes = 14_000L,
            dexFiles = listOf(ApkDexSummary("classes.dex", 5_500L, 52, 260, 110, 540)),
            categories = listOf(
                ApkCategorySummary(ApkEntryCategory.DEX, 1, 5_500L, 2_500L),
                ApkCategorySummary(ApkEntryCategory.ASSETS, 1, 5_500L, 4_500L),
                ApkCategorySummary(ApkEntryCategory.RESOURCES, 1, 3_000L, 2_000L),
            ),
            entries = listOf(
                ApkEntryUi("classes.dex", ApkEntryCategory.DEX, 5_500L, 2_500L),
                ApkEntryUi("assets/new.bin", ApkEntryCategory.ASSETS, 5_500L, 4_500L),
                ApkEntryUi("res/raw/keep.txt", ApkEntryCategory.RESOURCES, 3_000L, 2_000L),
            ),
        )

        val diff = diffApks(oldApk, newApk)
        assertEquals(1_500L, diff.fileDeltaBytes)
        assertEquals(2_000L, diff.unpackedDeltaBytes)
        assertEquals(1, diff.addedCount)
        assertEquals(1, diff.removedCount)
        assertEquals(1, diff.modifiedCount)
        assertEquals(1, diff.unchangedCount)
        assertEquals("assets/new.bin", diff.entries.first().path)
        assertEquals(ApkDiffKind.ADDED, diff.entries.first().kind)
        val dex = diff.dexDeltas.single()
        assertEquals(60, dex.deltaMethods)
        assertEquals(12, dex.deltaClasses)
        assertEquals(1_500L, dex.deltaBytes)
        assertTrue(diff.entries.last().kind == ApkDiffKind.UNCHANGED)
    }

    @Test
    fun formatsSignedDeltasAndPercentages() {
        assertEquals("0 B", formatSignedBytes(0L))
        assertEquals("+512 B", formatSignedBytes(512L))
        assertEquals("-2.0 KB", formatSignedBytes(-2048L))
        assertEquals("+25.0%", formatPercentDelta(1_000L, 1_250L))
        assertEquals("-10.0%", formatPercentDelta(1_000L, 900L))
        assertEquals("new", formatPercentDelta(0L, 500L))
    }
}
