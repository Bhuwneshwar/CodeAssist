package dev.ide.ui.backend

import androidx.compose.runtime.staticCompositionLocalOf
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow

enum class AdbConnectionStatus {
    DISCONNECTED,
    CONNECTING,
    AUTHORIZING,
    CONNECTED,
    ERROR,
}

enum class AdbQuickAction {
    LAUNCH_APP,
    FORCE_STOP,
    CLEAR_DATA,
    GRANT_ALL_PERMS,
    OPEN_DEEP_LINK,
}

data class DiscoveredAdbService(
    val name: String,
    val host: String,
    val port: Int,
    val isPairing: Boolean,
)

data class SavedAdbDevice(
    val id: String,
    val label: String,
    val host: String,
    val lastConnectPort: Int,
    val tlsEnabled: Boolean = true,
)

data class ShizukuUiState(
    val installed: Boolean = false,
    val running: Boolean = false,
    val permissionGranted: Boolean = false,
    val serviceBound: Boolean = false,
    val statusSummary: String = "Optional — install Shizuku for pairing-free silent installs",
)

data class AdbBridgeState(
    val status: AdbConnectionStatus = AdbConnectionStatus.DISCONNECTED,
    val connectedLabel: String? = null,
    val connectedHostPort: String? = null,
    val silentInstallEnabled: Boolean = true,
    val discoveredServices: List<DiscoveredAdbService> = emptyList(),
    val savedDevices: List<SavedAdbDevice> = emptyList(),
    val pairingBusy: Boolean = false,
    val lastError: String? = null,
    val lastStatusMessage: String? = null,
    val shizuku: ShizukuUiState = ShizukuUiState(),
)

interface AdbStreamSession {
    fun sendInput(text: String)
    fun sendCtrlC()
    fun resize(rows: Int, cols: Int) {}
    fun close()
}

/**
 * Host platform bridge for Wireless ADB (pairing, connecting, silent install, device quick-tools, interactive
 * shell, and system Logcat) plus local fallback shell. Passed alongside [FileActions] to keep the shared
 * multiplatform UI neutral.
 */
interface DeviceAdbBridge {
    val supported: Boolean get() = false
    val localShellSupported: Boolean get() = false
    val state: StateFlow<AdbBridgeState>
    val discoveryActive: StateFlow<Boolean>

    fun setDiscovery(active: Boolean) = Unit
    fun setSilentInstallEnabled(enabled: Boolean) = Unit
    fun refreshShizuku() = Unit
    fun requestShizukuPermission() = Unit

    suspend fun pair(host: String, port: Int, pairingCode: String): Result<String> =
        Result.failure(UnsupportedOperationException("Wireless ADB pairing is not supported on this host."))

    suspend fun connect(host: String, port: Int, tls: Boolean = true, label: String? = null): Result<String> =
        Result.failure(UnsupportedOperationException("Wireless ADB is not supported on this host."))

    suspend fun disconnect() = Unit
    suspend fun forgetDevice(id: String) = Unit

    suspend fun runShellCommand(command: String, onOutput: (String) -> Unit): Result<Int> =
        Result.failure(UnsupportedOperationException("ADB shell requires an active Wireless ADB connection."))

    suspend fun openInteractiveShell(useAdb: Boolean, workDir: String?, onOutput: (String) -> Unit): AdbStreamSession? = null

    suspend fun streamLogcat(packageFilter: String?, minLevel: Char, onLine: (String) -> Unit): AdbStreamSession? = null

    suspend fun quickAction(action: AdbQuickAction, packageName: String, extra: String = ""): Result<String> =
        Result.failure(UnsupportedOperationException("Quick actions require an active Wireless ADB connection."))

    object Unsupported : DeviceAdbBridge {
        override val state: StateFlow<AdbBridgeState> = MutableStateFlow(AdbBridgeState())
        override val discoveryActive: StateFlow<Boolean> = MutableStateFlow(false)
    }
}

val LocalDeviceAdbBridge = staticCompositionLocalOf<DeviceAdbBridge> { DeviceAdbBridge.Unsupported }
