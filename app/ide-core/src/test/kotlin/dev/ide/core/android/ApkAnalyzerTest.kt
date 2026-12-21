package dev.ide.core.android

import dev.ide.ui.backend.ApkEntryCategory
import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class ApkAnalyzerTest {

    @Test
    fun analyzesDexAbisCategoriesAndManifest() {
        val tempApk = Files.createTempFile("analyzer-test", ".apk")
        try {
            val dexBytes = ByteArray(112).apply {
                "dex\n039\u0000".encodeToByteArray().copyInto(this, 0)
                val bb = ByteBuffer.wrap(this).order(ByteOrder.LITTLE_ENDIAN)
                bb.putInt(0x38, 420) // stringIdsSize
                bb.putInt(0x50, 95)  // fieldIdsSize
                bb.putInt(0x58, 310) // methodIdsSize
                bb.putInt(0x60, 42)  // classDefsSize
            }
            val manifestXml = "<manifest package=\"com.rebyb.sample\"><uses-sdk android:minSdkVersion=\"26\"/></manifest>"
            ZipOutputStream(Files.newOutputStream(tempApk)).use { zos ->
                zos.putNextEntry(ZipEntry("classes.dex"))
                zos.write(dexBytes)
                zos.closeEntry()

                zos.putNextEntry(ZipEntry("lib/arm64-v8a/libfoo.so"))
                zos.write(ByteArray(2048))
                zos.closeEntry()

                zos.putNextEntry(ZipEntry("resources.arsc"))
                zos.write(ByteArray(512))
                zos.closeEntry()

                zos.putNextEntry(ZipEntry("AndroidManifest.xml"))
                zos.write(manifestXml.toByteArray(StandardCharsets.UTF_8))
                zos.closeEntry()

                zos.putNextEntry(ZipEntry("META-INF/CERT.RSA"))
                zos.write(byteArrayOf(1, 2, 3))
                zos.closeEntry()
            }

            val result = ApkAnalyzer.analyze(tempApk)
            assertNull(result.error)
            assertEquals(1, result.dexFiles.size)
            val dex = result.dexFiles.single()
            assertEquals("classes.dex", dex.name)
            assertEquals(42, dex.classCount)
            assertEquals(310, dex.methodCount)
            assertEquals(95, dex.fieldCount)
            assertEquals(420, dex.stringCount)

            assertEquals(1, result.abis.size)
            assertEquals("arm64-v8a", result.abis.single().abi)
            assertEquals(2048L, result.abis.single().totalBytes)
            assertTrue("v1" in result.signingSummary)
            assertNotNull(result.decodedManifestXml)
            assertTrue(result.categories.any { it.category == ApkEntryCategory.DEX })
            assertTrue(result.categories.any { it.category == ApkEntryCategory.NATIVE })
        } finally {
            Files.deleteIfExists(tempApk)
        }
    }

    @Test
    fun decodesBinaryAndroidManifestXml() {
        val axml = buildSyntheticBinaryManifest()
        val decoded = ApkAnalyzer.decodeBinaryManifest(axml)
        assertNotNull(decoded)
        assertEquals("com.rebyb.codeassist", decoded.packageName)
        assertEquals("1.2.3", decoded.versionName)
        assertEquals("12", decoded.versionCode)
        assertEquals("26", decoded.minSdk)
        assertEquals("36", decoded.targetSdk)
        assertEquals(listOf("android.permission.INTERNET"), decoded.permissions)
        assertEquals(listOf("com.rebyb.MainActivity"), decoded.activities)
        assertTrue("<manifest" in decoded.xml)
        assertTrue("android:name=\"android.permission.INTERNET\"" in decoded.xml)
    }

    private fun buildSyntheticBinaryManifest(): ByteArray {
        val poolStrings = listOf(
            "http://schemas.android.com/apk/res/android", // 0
            "android", // 1
            "manifest", // 2
            "package", // 3
            "versionCode", // 4
            "versionName", // 5
            "com.rebyb.codeassist", // 6
            "1.2.3", // 7
            "uses-sdk", // 8
            "minSdkVersion", // 9
            "targetSdkVersion", // 10
            "uses-permission", // 11
            "name", // 12
            "android.permission.INTERNET", // 13
            "application", // 14
            "activity", // 15
            "com.rebyb.MainActivity", // 16
        )
        val stringPool = encodeUtf8StringPool(poolStrings)
        val body = ByteArrayOutputStream()
        body.write(stringPool)
        body.write(nsChunk(0x0100, prefixIdx = 1, uriIdx = 0))
        body.write(
            startElement(
                nsIdx = -1,
                nameIdx = 2,
                attrs = listOf(
                    Attr(-1, 3, 6, 0x03, 6),
                    Attr(0, 4, -1, 0x10, 12),
                    Attr(0, 5, 7, 0x03, 7),
                ),
            ),
        )
        body.write(
            startElement(
                nsIdx = -1,
                nameIdx = 8,
                attrs = listOf(
                    Attr(0, 9, -1, 0x10, 26),
                    Attr(0, 10, -1, 0x10, 36),
                ),
            ),
        )
        body.write(endElement(-1, 8))
        body.write(startElement(-1, 11, listOf(Attr(0, 12, 13, 0x03, 13))))
        body.write(endElement(-1, 11))
        body.write(startElement(-1, 14, emptyList()))
        body.write(startElement(-1, 15, listOf(Attr(0, 12, 16, 0x03, 16))))
        body.write(endElement(-1, 15))
        body.write(endElement(-1, 14))
        body.write(endElement(-1, 2))
        body.write(nsChunk(0x0101, prefixIdx = 1, uriIdx = 0))

        val payload = body.toByteArray()
        val total = 8 + payload.size
        return ByteBuffer.allocate(total).order(ByteOrder.LITTLE_ENDIAN).apply {
            putShort(0x0003)
            putShort(8)
            putInt(total)
            put(payload)
        }.array()
    }

    private data class Attr(val ns: Int, val name: Int, val rawVal: Int, val type: Int, val data: Int)

    private fun encodeUtf8StringPool(items: List<String>): ByteArray {
        val data = ByteArrayOutputStream()
        val offsets = IntArray(items.size)
        for ((i, s) in items.withIndex()) {
            offsets[i] = data.size()
            val utf8 = s.toByteArray(StandardCharsets.UTF_8)
            data.write(s.length)
            data.write(utf8.size)
            data.write(utf8)
            data.write(0)
        }
        while (data.size() % 4 != 0) data.write(0)
        val headerSize = 28
        val stringsStart = headerSize + items.size * 4
        val chunkSize = stringsStart + data.size()
        return ByteBuffer.allocate(chunkSize).order(ByteOrder.LITTLE_ENDIAN).apply {
            putShort(0x0001)
            putShort(headerSize.toShort())
            putInt(chunkSize)
            putInt(items.size)
            putInt(0) // styleCount
            putInt(1 shl 8) // UTF-8
            putInt(stringsStart)
            putInt(0) // stylesStart
            offsets.forEach { putInt(it) }
            put(data.toByteArray())
        }.array()
    }

    private fun nsChunk(type: Int, prefixIdx: Int, uriIdx: Int): ByteArray =
        ByteBuffer.allocate(24).order(ByteOrder.LITTLE_ENDIAN).apply {
            putShort(type.toShort())
            putShort(16)
            putInt(24)
            putInt(1)
            putInt(-1)
            putInt(prefixIdx)
            putInt(uriIdx)
        }.array()

    private fun startElement(nsIdx: Int, nameIdx: Int, attrs: List<Attr>): ByteArray {
        val size = 36 + attrs.size * 20
        return ByteBuffer.allocate(size).order(ByteOrder.LITTLE_ENDIAN).apply {
            putShort(0x0102)
            putShort(16)
            putInt(size)
            putInt(1)
            putInt(-1)
            putInt(nsIdx)
            putInt(nameIdx)
            putShort(20) // attributeStart relative to headerSize (16)
            putShort(20) // attributeSize
            putShort(attrs.size.toShort())
            putShort(0) // idIndex
            putShort(0) // classIndex
            putShort(0) // styleIndex
            for (a in attrs) {
                putInt(a.ns)
                putInt(a.name)
                putInt(a.rawVal)
                putShort(8)
                put(0)
                put(a.type.toByte())
                putInt(a.data)
            }
        }.array()
    }

    private fun endElement(nsIdx: Int, nameIdx: Int): ByteArray =
        ByteBuffer.allocate(24).order(ByteOrder.LITTLE_ENDIAN).apply {
            putShort(0x0103)
            putShort(16)
            putInt(24)
            putInt(1)
            putInt(-1)
            putInt(nsIdx)
            putInt(nameIdx)
        }.array()
}
