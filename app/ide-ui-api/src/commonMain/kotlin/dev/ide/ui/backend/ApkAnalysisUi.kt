package dev.ide.ui.backend

/** Coarse bucket for entries inside an `.apk` archive, used by the APK Analyzer overview and filters. */
enum class ApkEntryCategory {
    DEX,
    NATIVE,
    RESOURCES,
    ASSETS,
    MANIFEST,
    SIGNING,
    OTHER,
}

/** Per-DEX file summary decoded from a Dalvik header (`classes*.dex`). */
data class ApkDexSummary(
    val name: String,
    val sizeBytes: Long,
    val classCount: Int,
    val methodCount: Int,
    val fieldCount: Int,
    val stringCount: Int,
)

/** Native library summary grouped by Android ABI folder (under the `lib/<abi>/` directory). */
data class ApkAbiSummary(
    val abi: String,
    val libCount: Int,
    val totalBytes: Long,
)

/** Aggregated size and file count for one [ApkEntryCategory]. */
data class ApkCategorySummary(
    val category: ApkEntryCategory,
    val fileCount: Int,
    val uncompressedBytes: Long,
    val compressedBytes: Long,
)

/** Single entry inside an analyzed APK archive. */
data class ApkEntryUi(
    val path: String,
    val category: ApkEntryCategory,
    val uncompressedBytes: Long,
    val compressedBytes: Long,
)

/** Full inspection result for an `.apk` file surfaced by the APK Analyzer screen. */
data class ApkAnalysisUi(
    val filePath: String,
    val fileName: String,
    val fileSizeBytes: Long,
    val totalUncompressedBytes: Long,
    val packageName: String? = null,
    val versionName: String? = null,
    val versionCode: String? = null,
    val minSdk: String? = null,
    val targetSdk: String? = null,
    val permissions: List<String> = emptyList(),
    val activities: List<String> = emptyList(),
    val services: List<String> = emptyList(),
    val receivers: List<String> = emptyList(),
    val providers: List<String> = emptyList(),
    val dexFiles: List<ApkDexSummary> = emptyList(),
    val abis: List<ApkAbiSummary> = emptyList(),
    val categories: List<ApkCategorySummary> = emptyList(),
    val entries: List<ApkEntryUi> = emptyList(),
    val decodedManifestXml: String? = null,
    val signingSummary: String = "Unknown",
    val error: String? = null,
)
