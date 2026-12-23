package dev.ide.core.adb

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption

/**
 * Persistent Wireless ADB configuration shared between the UI process and the isolated `:build` daemon.
 * Both processes resolve the same `filesDir/adb/` directory on Android, so pairing/connecting in the UI
 * immediately enables silent ADB install and `androidTest` inside `:build`.
 */
data class AdbPersistedState(
    val silentInstallEnabled: Boolean = true,
    val activeHost: String? = null,
    val activePort: Int = 0,
    val activeTls: Boolean = true,
    val activeLabel: String? = null,
    val devices: List<PersistedAdbDevice> = emptyList(),
)

data class PersistedAdbDevice(
    val id: String,
    val label: String,
    val host: String,
    val lastConnectPort: Int,
    val tlsEnabled: Boolean = true,
)

class AdbStore(private val adbDir: Path) {
    private val file: Path = adbDir.resolve("adb-state.json")
    private val json = Json { prettyPrint = true }

    @Synchronized
    fun load(): AdbPersistedState {
        if (!Files.isRegularFile(file)) return AdbPersistedState()
        return runCatching {
            val text = String(Files.readAllBytes(file), Charsets.UTF_8)
            val root = Json.parseToJsonElement(text).jsonObject
            val devices = (root["devices"] as? JsonArray).orEmpty().mapNotNull { el ->
                val obj = el as? JsonObject ?: return@mapNotNull null
                val id = obj["id"]?.jsonPrimitive?.content ?: return@mapNotNull null
                val label = obj["label"]?.jsonPrimitive?.content ?: id
                val host = obj["host"]?.jsonPrimitive?.content ?: return@mapNotNull null
                val port = obj["lastConnectPort"]?.jsonPrimitive?.intOrNull ?: return@mapNotNull null
                val tls = obj["tlsEnabled"]?.jsonPrimitive?.booleanOrNull ?: true
                PersistedAdbDevice(id = id, label = label, host = host, lastConnectPort = port, tlsEnabled = tls)
            }
            AdbPersistedState(
                silentInstallEnabled = root["silentInstallEnabled"]?.jsonPrimitive?.booleanOrNull ?: true,
                activeHost = root["activeHost"]?.jsonPrimitive?.content?.takeIf { it.isNotBlank() },
                activePort = root["activePort"]?.jsonPrimitive?.intOrNull ?: 0,
                activeTls = root["activeTls"]?.jsonPrimitive?.booleanOrNull ?: true,
                activeLabel = root["activeLabel"]?.jsonPrimitive?.content?.takeIf { it.isNotBlank() },
                devices = devices,
            )
        }.getOrDefault(AdbPersistedState())
    }

    @Synchronized
    fun save(state: AdbPersistedState) {
        Files.createDirectories(adbDir)
        val root = buildJsonObject {
            put("silentInstallEnabled", state.silentInstallEnabled)
            state.activeHost?.let { put("activeHost", it) }
            put("activePort", state.activePort)
            put("activeTls", state.activeTls)
            state.activeLabel?.let { put("activeLabel", it) }
            put(
                "devices",
                buildJsonArray {
                    for (d in state.devices) {
                        add(
                            buildJsonObject {
                                put("id", d.id)
                                put("label", d.label)
                                put("host", d.host)
                                put("lastConnectPort", d.lastConnectPort)
                                put("tlsEnabled", d.tlsEnabled)
                            },
                        )
                    }
                },
            )
        }
        val tmp = adbDir.resolve("adb-state.json.tmp")
        Files.write(tmp, json.encodeToString(JsonObject.serializer(), root).toByteArray(Charsets.UTF_8))
        Files.move(tmp, file, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE)
    }

    @Synchronized
    fun update(block: (AdbPersistedState) -> AdbPersistedState): AdbPersistedState {
        val next = block(load())
        save(next)
        return next
    }
}
