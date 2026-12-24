package dev.ide.ui.backend

import androidx.compose.runtime.staticCompositionLocalOf
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow

data class InspectorOverviewUi(
    val packageName: String = "",
    val pid: Int = 0,
    val activityName: String = "",
    val heapUsedMb: Int = 0,
    val heapMaxMb: Int = 0,
    val threads: List<String> = emptyList(),
)

data class DbTableUi(
    val name: String,
    val rowCount: Int,
    val createSql: String,
)

data class DatabaseFileUi(
    val name: String,
    val sizeBytes: Long,
    val tables: List<DbTableUi>,
)

data class SqlQueryResultUi(
    val columns: List<String> = emptyList(),
    val rows: List<List<String>> = emptyList(),
    val rowCount: Int = 0,
    val durationMs: Long = 0L,
    val message: String? = null,
    val error: String? = null,
)

data class SharedPrefEntryUi(
    val key: String,
    val type: String,
    val value: String,
)

data class SharedPrefFileUi(
    val name: String,
    val entries: List<SharedPrefEntryUi>,
)

data class LayoutNodeUi(
    val id: String,
    val className: String,
    val viewId: String? = null,
    val left: Int = 0,
    val top: Int = 0,
    val right: Int = 0,
    val bottom: Int = 0,
    val visibility: String = "VISIBLE",
    val text: String? = null,
    val contentDesc: String? = null,
    val clickable: Boolean = false,
    val enabled: Boolean = true,
    val alpha: Float = 1f,
    val padding: List<Int> = emptyList(),
    val children: List<LayoutNodeUi> = emptyList(),
    val isCompose: Boolean = false,
    val semantics: String? = null,
)

data class LayoutSnapshotUi(
    val activityName: String = "",
    val screenWidth: Int = 1080,
    val screenHeight: Int = 2400,
    val root: LayoutNodeUi? = null,
    val error: String? = null,
)

data class NetworkRequestUi(
    val id: Long,
    val timestampMs: Long,
    val method: String,
    val url: String,
    val statusCode: Int,
    val durationMs: Long,
    val requestHeaders: String = "",
    val responseHeaders: String = "",
    val requestPreview: String = "",
    val responsePreview: String = "",
    val source: String = "",
)

data class AppInspectorState(
    val connected: Boolean = false,
    val packageName: String = "",
    val pid: Int = 0,
    val loading: Boolean = false,
    val overview: InspectorOverviewUi = InspectorOverviewUi(),
    val databases: List<DatabaseFileUi> = emptyList(),
    val sqlResult: SqlQueryResultUi? = null,
    val sharedPrefs: List<SharedPrefFileUi> = emptyList(),
    val layoutSnapshot: LayoutSnapshotUi? = null,
    val networkRequests: List<NetworkRequestUi> = emptyList(),
    val activeSocketsNote: String = "",
    val errorMessage: String? = null,
)

/**
 * Multiplatform host bridge for App Inspection (SQLite Databases, SharedPreferences, Live View Hierarchy,
 * Network Traffic, and Process/Threads) powered on Android by the injected debug Binder agent.
 */
interface AppInspectorBridge {
    val supported: Boolean
    val state: StateFlow<AppInspectorState>

    suspend fun refreshAll() {}
    suspend fun refreshOverview() {}
    suspend fun refreshDatabases() {}
    suspend fun executeSql(dbName: String, sql: String) {}
    suspend fun refreshSharedPrefs() {}
    suspend fun updateSharedPref(file: String, key: String, type: String, value: String, remove: Boolean = false): String? =
        "App Inspector requires a running Android debug build"

    suspend fun captureLayout() {}
    suspend fun refreshNetwork() {}
    suspend fun clearNetwork() {}

    object Unsupported : AppInspectorBridge {
        override val supported: Boolean = false
        override val state: StateFlow<AppInspectorState> = MutableStateFlow(AppInspectorState())
    }
}

val LocalAppInspectorBridge = staticCompositionLocalOf<AppInspectorBridge> { AppInspectorBridge.Unsupported }
