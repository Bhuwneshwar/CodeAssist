package dev.ide.core.android

import dev.ide.ui.backend.ApkAbiSummary
import dev.ide.ui.backend.ApkAnalysisUi
import dev.ide.ui.backend.ApkCategorySummary
import dev.ide.ui.backend.ApkDexSummary
import dev.ide.ui.backend.ApkEntryCategory
import dev.ide.ui.backend.ApkEntryUi
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.channels.FileChannel
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardOpenOption
import java.util.zip.ZipFile

/**
 * Pure-JVM analyzer for `.apk` archives: inspects ZIP entry sizes, Dalvik DEX headers (class/method/field/string
 * counts), native ABI breakdowns, APK v1/v2+ signing status, and decodes binary `AndroidManifest.xml` (AXML)
 * into readable XML + extracted metadata.
 */
internal object ApkAnalyzer {

    fun analyze(apkPath: Path): ApkAnalysisUi {
        val name = apkPath.fileName?.toString() ?: apkPath.toString()
        if (!Files.isRegularFile(apkPath)) {
            return ApkAnalysisUi(
                filePath = apkPath.toString(),
                fileName = name,
                fileSizeBytes = 0L,
                totalUncompressedBytes = 0L,
                error = "APK file not found: $apkPath",
            )
        }
        val fileSize = runCatching { Files.size(apkPath) }.getOrDefault(0L)
        return try {
            ZipFile(apkPath.toFile()).use { zip ->
                val entries = ArrayList<ApkEntryUi>()
                val dexFiles = ArrayList<ApkDexSummary>()
                val abiCounts = LinkedHashMap<String, Pair<Int, Long>>()
                val catStats = LinkedHashMap<ApkEntryCategory, Triple<Int, Long, Long>>()
                var totalUncompressed = 0L
                var hasV1Sig = false
                var manifestBytes: ByteArray? = null

                val enumEntries = zip.entries()
                while (enumEntries.hasMoreElements()) {
                    val e = enumEntries.nextElement()
                    if (e.isDirectory) continue
                    val path = e.name
                    val uncomp = e.size.coerceAtLeast(0L)
                    val comp = e.compressedSize.coerceAtLeast(0L)
                    totalUncompressed += uncomp

                    val cat = categorize(path)
                    entries += ApkEntryUi(path, cat, uncomp, comp)

                    val prev = catStats[cat] ?: Triple(0, 0L, 0L)
                    catStats[cat] = Triple(prev.first + 1, prev.second + uncomp, prev.third + comp)

                    if (path == "AndroidManifest.xml") {
                        manifestBytes = zip.getInputStream(e).use { it.readBytes() }
                    } else if (path.startsWith("classes") && path.endsWith(".dex") && '/' !in path) {
                        val header = ByteArray(112)
                        val read = zip.getInputStream(e).use { input ->
                            var off = 0
                            while (off < header.size) {
                                val n = input.read(header, off, header.size - off)
                                if (n <= 0) break
                                off += n
                            }
                            off
                        }
                        parseDexHeader(path, uncomp, header, read)?.let { dexFiles += it }
                    } else if (path.startsWith("lib/") && path.endsWith(".so")) {
                        val abi = path.removePrefix("lib/").substringBefore('/')
                        if (abi.isNotEmpty() && abi != path) {
                            val cur = abiCounts[abi] ?: (0 to 0L)
                            abiCounts[abi] = (cur.first + 1) to (cur.second + uncomp)
                        }
                    } else if (path.startsWith("META-INF/") && (path.endsWith(".RSA") || path.endsWith(".DSA") || path.endsWith(".EC"))) {
                        hasV1Sig = true
                    }
                }

                val hasV2Block = hasApkSigningBlockV2Plus(apkPath)
                val signingSummary = when {
                    hasV2Block && hasV1Sig -> "Signed (v1 + v2/v3 APK Signature)"
                    hasV2Block -> "Signed (v2/v3 APK Signature)"
                    hasV1Sig -> "Signed (v1 JAR Signature)"
                    else -> "Unsigned"
                }

                val manifest = manifestBytes?.let { runCatching { decodeBinaryManifest(it) }.getOrNull() }
                val sortedEntries = entries.sortedByDescending { it.uncompressedBytes }
                val categories = ApkEntryCategory.entries.mapNotNull { cat ->
                    catStats[cat]?.let { (count, uncomp, comp) -> ApkCategorySummary(cat, count, uncomp, comp) }
                }.sortedByDescending { it.uncompressedBytes }
                val abis = abiCounts.entries.map { (abi, pair) ->
                    ApkAbiSummary(abi, pair.first, pair.second)
                }.sortedByDescending { it.totalBytes }
                val sortedDex = dexFiles.sortedWith(compareBy<ApkDexSummary> {
                    if (it.name == "classes.dex") 0 else 1
                }.thenBy { it.name })

                ApkAnalysisUi(
                    filePath = apkPath.toString(),
                    fileName = name,
                    fileSizeBytes = fileSize,
                    totalUncompressedBytes = totalUncompressed,
                    packageName = manifest?.packageName,
                    versionName = manifest?.versionName,
                    versionCode = manifest?.versionCode,
                    minSdk = manifest?.minSdk,
                    targetSdk = manifest?.targetSdk,
                    permissions = manifest?.permissions.orEmpty(),
                    activities = manifest?.activities.orEmpty(),
                    services = manifest?.services.orEmpty(),
                    receivers = manifest?.receivers.orEmpty(),
                    providers = manifest?.providers.orEmpty(),
                    dexFiles = sortedDex,
                    abis = abis,
                    categories = categories,
                    entries = sortedEntries,
                    decodedManifestXml = manifest?.xml,
                    signingSummary = signingSummary,
                )
            }
        } catch (t: Throwable) {
            ApkAnalysisUi(
                filePath = apkPath.toString(),
                fileName = name,
                fileSizeBytes = fileSize,
                totalUncompressedBytes = 0L,
                error = t.message ?: t::class.simpleName ?: "Failed to analyze APK",
            )
        }
    }

    private fun categorize(path: String): ApkEntryCategory = when {
        path == "AndroidManifest.xml" -> ApkEntryCategory.MANIFEST
        path.startsWith("classes") && path.endsWith(".dex") && '/' !in path -> ApkEntryCategory.DEX
        path.startsWith("lib/") -> ApkEntryCategory.NATIVE
        path == "resources.arsc" || path.startsWith("res/") -> ApkEntryCategory.RESOURCES
        path.startsWith("assets/") -> ApkEntryCategory.ASSETS
        path.startsWith("META-INF/") -> ApkEntryCategory.SIGNING
        else -> ApkEntryCategory.OTHER
    }

    internal fun parseDexHeader(name: String, sizeBytes: Long, header: ByteArray, length: Int): ApkDexSummary? {
        if (length < 104) return null
        if (header[0] != 'd'.code.toByte() || header[1] != 'e'.code.toByte() || header[2] != 'x'.code.toByte() || header[3] != '\n'.code.toByte()) {
            return null
        }
        val bb = ByteBuffer.wrap(header, 0, length).order(ByteOrder.LITTLE_ENDIAN)
        val stringIds = bb.getInt(0x38).coerceAtLeast(0)
        val fieldIds = bb.getInt(0x50).coerceAtLeast(0)
        val methodIds = bb.getInt(0x58).coerceAtLeast(0)
        val classDefs = bb.getInt(0x60).coerceAtLeast(0)
        return ApkDexSummary(
            name = name,
            sizeBytes = sizeBytes,
            classCount = classDefs,
            methodCount = methodIds,
            fieldCount = fieldIds,
            stringCount = stringIds,
        )
    }

    private fun hasApkSigningBlockV2Plus(apkPath: Path): Boolean = runCatching {
        FileChannel.open(apkPath, StandardOpenOption.READ).use { ch ->
            val size = ch.size()
            if (size < 22) return false
            val tailSize = minOf(size, 65_557L).toInt()
            val tailBuf = ByteBuffer.allocate(tailSize).order(ByteOrder.LITTLE_ENDIAN)
            ch.read(tailBuf, size - tailSize)
            tailBuf.flip()
            val bytes = tailBuf.array()
            var eocdPos = -1
            for (i in tailSize - 22 downTo 0) {
                if (bytes[i] == 0x50.toByte() && bytes[i + 1] == 0x4b.toByte() &&
                    bytes[i + 2] == 0x05.toByte() && bytes[i + 3] == 0x06.toByte()
                ) {
                    val commentLen = ((bytes[i + 20].toInt() and 0xFF) or ((bytes[i + 21].toInt() and 0xFF) shl 8))
                    if (i + 22 + commentLen == tailSize) {
                        eocdPos = i
                        break
                    }
                }
            }
            if (eocdPos < 0) return false
            val cdOffset = ByteBuffer.wrap(bytes, eocdPos + 16, 4).order(ByteOrder.LITTLE_ENDIAN).int.toLong() and 0xFFFF_FFFFL
            if (cdOffset < 24 || cdOffset > size) return false
            val magicBuf = ByteBuffer.allocate(16)
            ch.read(magicBuf, cdOffset - 16)
            String(magicBuf.array(), StandardCharsets.US_ASCII) == "APK Sig Block 42"
        }
    }.getOrDefault(false)

    internal class DecodedManifest(
        val xml: String,
        val packageName: String?,
        val versionName: String?,
        val versionCode: String?,
        val minSdk: String?,
        val targetSdk: String?,
        val permissions: List<String>,
        val activities: List<String>,
        val services: List<String>,
        val receivers: List<String>,
        val providers: List<String>,
    )

    internal fun decodeBinaryManifest(bytes: ByteArray): DecodedManifest? {
        if (bytes.size < 8) return null
        val bb = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN)
        val rootType = bb.getShort(0).toInt() and 0xFFFF
        if (rootType != 0x0003) {
            // Plain text XML fallback (e.g. uncompiled manifest in tests).
            val text = String(bytes, StandardCharsets.UTF_8)
            return if (text.trimStart().startsWith("<")) DecodedManifest(
                xml = text,
                packageName = null,
                versionName = null,
                versionCode = null,
                minSdk = null,
                targetSdk = null,
                permissions = emptyList(),
                activities = emptyList(),
                services = emptyList(),
                receivers = emptyList(),
                providers = emptyList(),
            ) else null
        }

        val rootHeaderSize = bb.getShort(2).toInt() and 0xFFFF
        var pos = rootHeaderSize
        var strings: List<String> = emptyList()
        val nsPrefixes = LinkedHashMap<String, String>()
        val pendingNs = ArrayList<Pair<String, String>>()

        var packageName: String? = null
        var versionName: String? = null
        var versionCode: String? = null
        var minSdk: String? = null
        var targetSdk: String? = null
        val permissions = LinkedHashSet<String>()
        val activities = LinkedHashSet<String>()
        val services = LinkedHashSet<String>()
        val receivers = LinkedHashSet<String>()
        val providers = LinkedHashSet<String>()

        val xml = StringBuilder("<?xml version=\"1.0\" encoding=\"utf-8\"?>\n")
        var depth = 0

        fun str(index: Int): String? = if (index in strings.indices) strings[index] else null
        fun qName(nsIdx: Int, nameIdx: Int): String {
            val rawName = str(nameIdx) ?: ""
            val ns = str(nsIdx)
            val prefix = if (!ns.isNullOrEmpty()) nsPrefixes[ns] else null
            return if (!prefix.isNullOrEmpty()) "$prefix:$rawName" else rawName
        }

        while (pos + 8 <= bytes.size) {
            val chunkType = bb.getShort(pos).toInt() and 0xFFFF
            val headerSize = bb.getShort(pos + 2).toInt() and 0xFFFF
            val chunkSize = bb.getInt(pos + 4)
            if (chunkSize < 8 || pos + chunkSize > bytes.size) break

            when (chunkType) {
                0x0001 -> strings = readStringPool(bytes, pos)
                0x0100 -> if (pos + 24 <= bytes.size) {
                    val prefix = str(bb.getInt(pos + 16))
                    val uri = str(bb.getInt(pos + 20))
                    if (!prefix.isNullOrEmpty() && !uri.isNullOrEmpty()) {
                        nsPrefixes[uri] = prefix
                        pendingNs += prefix to uri
                    }
                }
                0x0102 -> if (pos + 36 <= bytes.size) {
                    val nsIdx = bb.getInt(pos + 16)
                    val nameIdx = bb.getInt(pos + 20)
                    val attrStart = bb.getShort(pos + 24).toInt() and 0xFFFF
                    val attrSize = (bb.getShort(pos + 26).toInt() and 0xFFFF).coerceAtLeast(20)
                    val attrCount = bb.getShort(pos + 28).toInt() and 0xFFFF
                    val tagName = qName(nsIdx, nameIdx)

                    val indent = "  ".repeat(depth)
                    xml.append(indent).append('<').append(tagName)
                    if (pendingNs.isNotEmpty()) {
                        for ((p, u) in pendingNs) {
                            xml.append(" xmlns:").append(p).append("=\"").append(escapeXml(u)).append('"')
                        }
                        pendingNs.clear()
                    }

                    val attrsOffset = pos + headerSize + attrStart
                    val attrs = LinkedHashMap<String, String>()
                    for (a in 0 until attrCount) {
                        val ao = attrsOffset + a * attrSize
                        if (ao + 20 > pos + chunkSize) break
                        val aNs = bb.getInt(ao)
                        val aNameIdx = bb.getInt(ao + 4)
                        val rawValIdx = bb.getInt(ao + 8)
                        val valType = (bb.get(ao + 15).toInt() and 0xFF)
                        val valData = bb.getInt(ao + 16)
                        val aKey = qName(aNs, aNameIdx)
                        val aVal = str(rawValIdx) ?: formatTypedValue(valType, valData, ::str)
                        attrs[aKey] = aVal
                        xml.append('\n').append(indent).append("    ")
                            .append(aKey).append("=\"").append(escapeXml(aVal)).append('"')
                    }
                    xml.append(">\n")
                    depth++

                    when (tagName) {
                        "manifest" -> {
                            packageName = attrs["package"] ?: packageName
                            versionCode = attrs["android:versionCode"] ?: attrs["versionCode"] ?: versionCode
                            versionName = attrs["android:versionName"] ?: attrs["versionName"] ?: versionName
                        }
                        "uses-sdk" -> {
                            minSdk = attrs["android:minSdkVersion"] ?: attrs["minSdkVersion"] ?: minSdk
                            targetSdk = attrs["android:targetSdkVersion"] ?: attrs["targetSdkVersion"] ?: targetSdk
                        }
                        "uses-permission", "uses-permission-sdk-23" -> {
                            (attrs["android:name"] ?: attrs["name"])?.let { permissions += it }
                        }
                        "activity", "activity-alias" -> {
                            (attrs["android:name"] ?: attrs["name"])?.let { activities += it }
                        }
                        "service" -> {
                            (attrs["android:name"] ?: attrs["name"])?.let { services += it }
                        }
                        "receiver" -> {
                            (attrs["android:name"] ?: attrs["name"])?.let { receivers += it }
                        }
                        "provider" -> {
                            (attrs["android:name"] ?: attrs["name"])?.let { providers += it }
                        }
                    }
                }
                0x0103 -> if (pos + 24 <= bytes.size) {
                    depth = (depth - 1).coerceAtLeast(0)
                    val tagName = qName(bb.getInt(pos + 16), bb.getInt(pos + 20))
                    xml.append("  ".repeat(depth)).append("</").append(tagName).append(">\n")
                }
            }
            pos += chunkSize
        }

        return DecodedManifest(
            xml = xml.toString().trimEnd(),
            packageName = packageName,
            versionName = versionName,
            versionCode = versionCode,
            minSdk = minSdk,
            targetSdk = targetSdk,
            permissions = permissions.toList(),
            activities = activities.toList(),
            services = services.toList(),
            receivers = receivers.toList(),
            providers = providers.toList(),
        )
    }

    private fun readStringPool(bytes: ByteArray, pos: Int): List<String> {
        val bb = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN)
        val headerSize = bb.getShort(pos + 2).toInt() and 0xFFFF
        val stringCount = bb.getInt(pos + 8)
        val flags = bb.getInt(pos + 16)
        val stringsStart = bb.getInt(pos + 20)
        val isUtf8 = (flags and (1 shl 8)) != 0
        val offsetsStart = pos + headerSize
        val dataBase = pos + stringsStart
        val out = ArrayList<String>(stringCount.coerceIn(0, 100_000))
        for (i in 0 until stringCount) {
            if (offsetsStart + i * 4 + 4 > bytes.size) break
            val strOffset = dataBase + bb.getInt(offsetsStart + i * 4)
            if (strOffset < 0 || strOffset >= bytes.size) {
                out += ""
                continue
            }
            out += if (isUtf8) readUtf8PoolEntry(bytes, strOffset) else readUtf16PoolEntry(bytes, strOffset)
        }
        return out
    }

    private fun readUtf8PoolEntry(bytes: ByteArray, offset: Int): String {
        var p = offset
        if (p >= bytes.size) return ""
        if ((bytes[p].toInt() and 0x80) != 0) p += 2 else p += 1 // skip char count
        if (p >= bytes.size) return ""
        val byteLen = if ((bytes[p].toInt() and 0x80) != 0) {
            if (p + 1 >= bytes.size) return ""
            val v = ((bytes[p].toInt() and 0x7F) shl 8) or (bytes[p + 1].toInt() and 0xFF)
            p += 2
            v
        } else {
            val v = bytes[p].toInt() and 0x7F
            p += 1
            v
        }
        val end = (p + byteLen).coerceAtMost(bytes.size)
        return String(bytes, p, (end - p).coerceAtLeast(0), StandardCharsets.UTF_8)
    }

    private fun readUtf16PoolEntry(bytes: ByteArray, offset: Int): String {
        if (offset + 2 > bytes.size) return ""
        var p = offset
        val first = (bytes[p].toInt() and 0xFF) or ((bytes[p + 1].toInt() and 0xFF) shl 8)
        val charLen = if ((first and 0x8000) != 0) {
            if (p + 4 > bytes.size) return ""
            val second = (bytes[p + 2].toInt() and 0xFF) or ((bytes[p + 3].toInt() and 0xFF) shl 8)
            p += 4
            ((first and 0x7FFF) shl 16) or second
        } else {
            p += 2
            first
        }
        val byteLen = (charLen * 2).coerceAtMost((bytes.size - p).coerceAtLeast(0))
        return String(bytes, p, byteLen, StandardCharsets.UTF_16LE)
    }

    private fun formatTypedValue(type: Int, data: Int, str: (Int) -> String?): String = when (type) {
        0x01 -> "@0x${Integer.toHexString(data)}" // TYPE_REFERENCE
        0x03 -> str(data) ?: "" // TYPE_STRING
        0x04 -> java.lang.Float.intBitsToFloat(data).toString() // TYPE_FLOAT
        0x10 -> data.toString() // TYPE_INT_DEC
        0x11 -> "0x${Integer.toHexString(data)}" // TYPE_INT_HEX
        0x12 -> (data != 0).toString() // TYPE_INT_BOOLEAN
        0x1C, 0x1D, 0x1E, 0x1F -> "#${Integer.toHexString(data).padStart(8, '0')}" // COLOR
        else -> "0x${Integer.toHexString(data)}"
    }

    private fun escapeXml(s: String): String =
        s.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;").replace("\"", "&quot;")
}
