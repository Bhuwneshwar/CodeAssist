package dev.ide.core.applog

import java.io.File
import java.io.FileOutputStream
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.jsonArray

/**
 * Persistent ring store of captured [AppCrashRecord] entries on the IDE side.
 * Unlike Logcat lines, crashes are NEVER wiped when a new app process (new PID) connects — only explicit
 * [clear] removes them. Pure JVM & Android API-26 safe.
 */
class CrashHistoryStore(
    private val file: File?,
    private val maxEntries: Int = DEFAULT_MAX_ENTRIES,
) {
    private val lock = Any()
    private val records = ArrayList<AppCrashRecord>()
    private var loaded = false

    fun listFor(packages: Set<String>): List<AppCrashRecord> = synchronized(lock) {
        ensureLoadedLocked()
        if (packages.isEmpty()) return emptyList()
        records.filter { it.packageName in packages }
    }

    /** Persist [record] if its id has not already been seen. Returns true when newly added (false if duplicate). */
    fun record(record: AppCrashRecord): Boolean = synchronized(lock) {
        ensureLoadedLocked()
        if (records.any { it.id == record.id }) return false
        records.add(0, record)
        records.sortByDescending { it.timestampMs }
        while (records.size > maxEntries) {
            records.removeAt(records.size - 1)
        }
        saveLocked()
        true
    }

    fun clear(packages: Set<String>) = synchronized(lock) {
        ensureLoadedLocked()
        if (packages.isEmpty()) return
        val removed = records.removeAll { it.packageName in packages }
        if (removed) saveLocked()
    }

    private fun ensureLoadedLocked() {
        if (loaded) return
        loaded = true
        val f = file ?: return
        if (!f.isFile) return
        runCatching {
            val text = f.readText(Charsets.UTF_8)
            if (text.isBlank()) return
            val arr = json.parseToJsonElement(text).jsonArray
            for (el in arr) {
                CrashStackParser.parseCrashJson(el.toString())?.let { records.add(it) }
            }
            records.sortByDescending { it.timestampMs }
            while (records.size > maxEntries) {
                records.removeAt(records.size - 1)
            }
        }
    }

    private fun saveLocked() {
        val f = file ?: return
        runCatching {
            f.parentFile?.let { if (!it.exists()) it.mkdirs() }
            val arr = buildJsonArray {
                for (r in records) add(CrashStackParser.toJsonObject(r))
            }
            val bytes = arr.toString().toByteArray(Charsets.UTF_8)
            val tmp = File(f.parentFile, f.name + ".tmp")
            FileOutputStream(tmp).use { out ->
                out.write(bytes)
                out.flush()
            }
            if (!tmp.renameTo(f)) {
                FileOutputStream(f).use { out ->
                    out.write(bytes)
                    out.flush()
                }
                tmp.delete()
            }
        }
    }

    companion object {
        const val DEFAULT_MAX_ENTRIES = 50
        private val json = Json { ignoreUnknownKeys = true; isLenient = true }
    }
}
