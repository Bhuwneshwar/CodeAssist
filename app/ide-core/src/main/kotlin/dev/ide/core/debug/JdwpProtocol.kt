package dev.ide.core.debug

import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.EOFException
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * Pure-JVM JDWP (Java Debug Wire Protocol) binary constants, packet header codec, and big-endian reader/writer.
 * Designed for direct attachment over Android Wireless ADB `jdwp:<pid>` streams and loopback unit testing.
 */
object JdwpProtocol {
    val HANDSHAKE: ByteArray = "JDWP-Handshake".toByteArray(Charsets.US_ASCII)

    const val FLAG_COMMAND: Byte = 0x00
    const val FLAG_REPLY: Byte = (-128).toByte() // 0x80

    // Command sets
    const val CS_VIRTUAL_MACHINE: Byte = 1
    const val CS_REFERENCE_TYPE: Byte = 2
    const val CS_CLASS_TYPE: Byte = 3
    const val CS_METHOD: Byte = 6
    const val CS_OBJECT_REFERENCE: Byte = 9
    const val CS_STRING_REFERENCE: Byte = 10
    const val CS_THREAD_REFERENCE: Byte = 11
    const val CS_ARRAY_REFERENCE: Byte = 13
    const val CS_EVENT_REQUEST: Byte = 15
    const val CS_STACK_FRAME: Byte = 16
    const val CS_EVENT: Byte = 64

    // VirtualMachine commands
    const val VM_VERSION: Byte = 1
    const val VM_ID_SIZES: Byte = 7
    const val VM_SUSPEND: Byte = 8
    const val VM_RESUME: Byte = 9
    const val VM_EXIT: Byte = 10
    const val VM_DISPOSE: Byte = 6
    const val VM_ALL_THREADS: Byte = 4
    const val VM_ALL_CLASSES_WITH_GENERIC: Byte = 20

    // ReferenceType commands
    const val RT_SIGNATURE: Byte = 1
    const val RT_METHODS: Byte = 5
    const val RT_SOURCE_FILE: Byte = 7
    const val RT_FIELDS_WITH_GENERIC: Byte = 14
    const val RT_FIELDS: Byte = 4

    // Method commands
    const val METHOD_LINE_TABLE: Byte = 1
    const val METHOD_VARIABLE_TABLE: Byte = 2
    const val METHOD_VARIABLE_TABLE_WITH_GENERIC: Byte = 5

    // ObjectReference commands
    const val OBJ_REFERENCE_TYPE: Byte = 1
    const val OBJ_GET_VALUES: Byte = 2
    const val OBJ_DISABLE_COLLECTION: Byte = 7

    // StringReference commands
    const val STR_VALUE: Byte = 1

    // ThreadReference commands
    const val THREAD_NAME: Byte = 1
    const val THREAD_SUSPEND: Byte = 2
    const val THREAD_RESUME: Byte = 3
    const val THREAD_STATUS: Byte = 4
    const val THREAD_FRAMES: Byte = 6
    const val THREAD_FRAME_COUNT: Byte = 7

    // ArrayReference commands
    const val ARRAY_LENGTH: Byte = 1
    const val ARRAY_GET_VALUES: Byte = 2

    // EventRequest commands
    const val ER_SET: Byte = 1
    const val ER_CLEAR: Byte = 2
    const val ER_CLEAR_ALL_BREAKPOINTS: Byte = 3

    // StackFrame commands
    const val SF_GET_VALUES: Byte = 1
    const val SF_THIS_OBJECT: Byte = 3

    // Event commands
    const val EVENT_COMPOSITE: Byte = 100

    // Event kinds
    const val EK_SINGLE_STEP: Byte = 1
    const val EK_BREAKPOINT: Byte = 2
    const val EK_EXCEPTION: Byte = 4
    const val EK_CLASS_PREPARE: Byte = 8
    const val EK_VM_START: Byte = 90
    const val EK_VM_DEATH: Byte = 99

    // Suspend policies
    const val SUSPEND_NONE: Byte = 0
    const val SUSPEND_EVENT_THREAD: Byte = 1
    const val SUSPEND_ALL: Byte = 2

    // Modifiers
    const val MOD_COUNT: Byte = 1
    const val MOD_CLASS_MATCH: Byte = 5
    const val MOD_LOCATION_ONLY: Byte = 7
    const val MOD_STEP: Byte = 10

    // Step sizes / depths
    const val STEP_MIN: Int = 0
    const val STEP_LINE: Int = 1
    const val STEP_INTO: Int = 0
    const val STEP_OVER: Int = 1
    const val STEP_OUT: Int = 2

    // Value tags
    const val TAG_ARRAY: Int = '['.code
    const val TAG_BYTE: Int = 'B'.code
    const val TAG_CHAR: Int = 'C'.code
    const val TAG_OBJECT: Int = 'L'.code
    const val TAG_FLOAT: Int = 'F'.code
    const val TAG_DOUBLE: Int = 'D'.code
    const val TAG_INT: Int = 'I'.code
    const val TAG_LONG: Int = 'J'.code
    const val TAG_SHORT: Int = 'S'.code
    const val TAG_VOID: Int = 'V'.code
    const val TAG_BOOLEAN: Int = 'Z'.code
    const val TAG_STRING: Int = 's'.code
    const val TAG_THREAD: Int = 't'.code
    const val TAG_THREAD_GROUP: Int = 'g'.code
    const val TAG_CLASS_LOADER: Int = 'l'.code
    const val TAG_CLASS_OBJECT: Int = 'c'.code

    // Common error codes
    const val ERR_NONE: Short = 0
    const val ERR_ABSENT_INFORMATION: Short = 101

    fun readHandshake(input: DataInputStream) {
        val buf = ByteArray(HANDSHAKE.size)
        input.readFully(buf)
        if (!buf.contentEquals(HANDSHAKE)) {
            throw IOException("Invalid JDWP handshake response: ${String(buf, Charsets.US_ASCII)}")
        }
    }

    fun writeHandshake(output: DataOutputStream) {
        output.write(HANDSHAKE)
        output.flush()
    }

    fun encodeCommand(id: Int, commandSet: Byte, command: Byte, payload: ByteArray = ByteArray(0)): ByteArray {
        val total = 11 + payload.size
        val buf = ByteBuffer.allocate(total).order(ByteOrder.BIG_ENDIAN)
        buf.putInt(total)
        buf.putInt(id)
        buf.put(FLAG_COMMAND)
        buf.put(commandSet)
        buf.put(command)
        buf.put(payload)
        return buf.array()
    }

    fun encodeReply(id: Int, errorCode: Short = ERR_NONE, payload: ByteArray = ByteArray(0)): ByteArray {
        val total = 11 + payload.size
        val buf = ByteBuffer.allocate(total).order(ByteOrder.BIG_ENDIAN)
        buf.putInt(total)
        buf.putInt(id)
        buf.put(FLAG_REPLY)
        buf.putShort(errorCode)
        buf.put(payload)
        return buf.array()
    }

    fun readPacket(input: DataInputStream): JdwpPacket {
        val header = ByteArray(11)
        input.readFully(header)
        val buf = ByteBuffer.wrap(header).order(ByteOrder.BIG_ENDIAN)
        val length = buf.getInt()
        if (length < 11 || length > 32 * 1024 * 1024) {
            throw EOFException("Invalid JDWP packet length: $length")
        }
        val id = buf.getInt()
        val flags = buf.get()
        val b9 = buf.get()
        val b10 = buf.get()
        val payload = ByteArray(length - 11)
        if (payload.isNotEmpty()) input.readFully(payload)
        return if ((flags.toInt() and 0x80) != 0) {
            val err = (((b9.toInt() and 0xFF) shl 8) or (b10.toInt() and 0xFF)).toShort()
            JdwpPacket.Reply(id, flags, err, payload)
        } else {
            JdwpPacket.Command(id, flags, b9, b10, payload)
        }
    }

    /** Converts a JVM JNI signature like `Ljava/lang/String;` or `Lcom/example/MainActivity;` into readable class name. */
    fun signatureToClassName(signature: String): String {
        var sig = signature.trim()
        var arrays = 0
        while (sig.startsWith("[")) {
            arrays++
            sig = sig.substring(1)
        }
        val base = when {
            sig.startsWith("L") && sig.endsWith(";") -> sig.substring(1, sig.length - 1).replace('/', '.')
            sig == "Z" -> "boolean"
            sig == "B" -> "byte"
            sig == "C" -> "char"
            sig == "S" -> "short"
            sig == "I" -> "int"
            sig == "J" -> "long"
            sig == "F" -> "float"
            sig == "D" -> "double"
            sig == "V" -> "void"
            else -> sig
        }
        return if (arrays == 0) base else base + "[]".repeat(arrays)
    }

    fun classSignaturePackageHint(signature: String): String {
        val trimmed = signature.removePrefix("L").removeSuffix(";")
        val slash = trimmed.lastIndexOf('/')
        return if (slash > 0) trimmed.substring(0, slash) else ""
    }
}

sealed interface JdwpPacket {
    val id: Int
    val flags: Byte
    val payload: ByteArray

    data class Command(
        override val id: Int,
        override val flags: Byte,
        val commandSet: Byte,
        val command: Byte,
        override val payload: ByteArray,
    ) : JdwpPacket

    data class Reply(
        override val id: Int,
        override val flags: Byte,
        val errorCode: Short,
        override val payload: ByteArray,
    ) : JdwpPacket
}

data class JdwpIdSizes(
    val fieldIdSize: Int = 8,
    val methodIdSize: Int = 8,
    val objectIdSize: Int = 8,
    val referenceTypeIdSize: Int = 8,
    val frameIdSize: Int = 8,
)

data class JdwpLocation(
    val typeTag: Byte,
    val classId: Long,
    val methodId: Long,
    val index: Long,
)

sealed interface JdwpValue {
    val tag: Int
    val displayValue: String

    data class Primitive(override val tag: Int, override val displayValue: String) : JdwpValue
    data class ObjectRef(override val tag: Int, val objectId: Long, val typeHint: String = "Object") : JdwpValue {
        override val displayValue: String
            get() = if (objectId == 0L) "null" else "$typeHint#@${objectId.toString(16)}"
    }
    data class VoidVal(override val tag: Int = JdwpProtocol.TAG_VOID) : JdwpValue {
        override val displayValue: String = "void"
    }
}

class JdwpWriter {
    private val out = ByteArrayOutputStream(64)

    fun writeByte(v: Int): JdwpWriter { out.write(v and 0xFF); return this }
    fun writeBoolean(v: Boolean): JdwpWriter { out.write(if (v) 1 else 0); return this }
    fun writeShort(v: Int): JdwpWriter {
        out.write((v ushr 8) and 0xFF)
        out.write(v and 0xFF)
        return this
    }
    fun writeInt(v: Int): JdwpWriter {
        out.write((v ushr 24) and 0xFF)
        out.write((v ushr 16) and 0xFF)
        out.write((v ushr 8) and 0xFF)
        out.write(v and 0xFF)
        return this
    }
    fun writeLong(v: Long): JdwpWriter {
        for (shift in 56 downTo 0 step 8) out.write(((v ushr shift) and 0xFFL).toInt())
        return this
    }
    fun writeId(id: Long, size: Int): JdwpWriter {
        for (i in size - 1 downTo 0) out.write(((id ushr (i * 8)) and 0xFFL).toInt())
        return this
    }
    fun writeString(s: String): JdwpWriter {
        val bytes = s.toByteArray(Charsets.UTF_8)
        writeInt(bytes.size)
        out.write(bytes)
        return this
    }
    fun writeLocation(loc: JdwpLocation, sizes: JdwpIdSizes): JdwpWriter {
        writeByte(loc.typeTag.toInt())
        writeId(loc.classId, sizes.referenceTypeIdSize)
        writeId(loc.methodId, sizes.methodIdSize)
        writeLong(loc.index)
        return this
    }
    fun toByteArray(): ByteArray = out.toByteArray()
}

class JdwpReader(bytes: ByteArray) {
    private val buf = ByteBuffer.wrap(bytes).order(ByteOrder.BIG_ENDIAN)

    fun remaining(): Int = buf.remaining()
    fun readByte(): Byte = buf.get()
    fun readUByte(): Int = buf.get().toInt() and 0xFF
    fun readBoolean(): Boolean = readUByte() != 0
    fun readShort(): Short = buf.getShort()
    fun readChar(): Char = buf.getChar()
    fun readInt(): Int = buf.getInt()
    fun readLong(): Long = buf.getLong()
    fun readFloat(): Float = buf.getFloat()
    fun readDouble(): Double = buf.getDouble()

    fun readId(size: Int): Long = when (size) {
        4 -> buf.getInt().toLong() and 0xFFFFFFFFL
        8 -> buf.getLong()
        else -> {
            var acc = 0L
            repeat(size) { acc = (acc shl 8) or (buf.get().toInt() and 0xFF).toLong() }
            acc
        }
    }

    fun readString(): String {
        val len = readInt().coerceIn(0, buf.remaining())
        val bytes = ByteArray(len)
        buf.get(bytes)
        return String(bytes, Charsets.UTF_8)
    }

    fun readLocation(sizes: JdwpIdSizes): JdwpLocation = JdwpLocation(
        typeTag = readByte(),
        classId = readId(sizes.referenceTypeIdSize),
        methodId = readId(sizes.methodIdSize),
        index = readLong(),
    )

    fun readTaggedValue(sizes: JdwpIdSizes): JdwpValue {
        val tag = readUByte()
        return readUntaggedValue(tag, sizes)
    }

    fun readUntaggedValue(tag: Int, sizes: JdwpIdSizes): JdwpValue = when (tag) {
        JdwpProtocol.TAG_BOOLEAN -> JdwpValue.Primitive(tag, readBoolean().toString())
        JdwpProtocol.TAG_BYTE -> JdwpValue.Primitive(tag, readByte().toString())
        JdwpProtocol.TAG_CHAR -> JdwpValue.Primitive(tag, "'${readChar()}'")
        JdwpProtocol.TAG_SHORT -> JdwpValue.Primitive(tag, readShort().toString())
        JdwpProtocol.TAG_INT -> JdwpValue.Primitive(tag, readInt().toString())
        JdwpProtocol.TAG_LONG -> JdwpValue.Primitive(tag, readLong().toString())
        JdwpProtocol.TAG_FLOAT -> JdwpValue.Primitive(tag, readFloat().toString())
        JdwpProtocol.TAG_DOUBLE -> JdwpValue.Primitive(tag, readDouble().toString())
        JdwpProtocol.TAG_VOID -> JdwpValue.VoidVal(tag)
        JdwpProtocol.TAG_STRING -> JdwpValue.ObjectRef(tag, readId(sizes.objectIdSize), "String")
        JdwpProtocol.TAG_ARRAY -> JdwpValue.ObjectRef(tag, readId(sizes.objectIdSize), "Array")
        JdwpProtocol.TAG_THREAD -> JdwpValue.ObjectRef(tag, readId(sizes.objectIdSize), "Thread")
        JdwpProtocol.TAG_THREAD_GROUP -> JdwpValue.ObjectRef(tag, readId(sizes.objectIdSize), "ThreadGroup")
        JdwpProtocol.TAG_CLASS_LOADER -> JdwpValue.ObjectRef(tag, readId(sizes.objectIdSize), "ClassLoader")
        JdwpProtocol.TAG_CLASS_OBJECT -> JdwpValue.ObjectRef(tag, readId(sizes.objectIdSize), "Class")
        else -> JdwpValue.ObjectRef(tag, readId(sizes.objectIdSize), "Object")
    }
}
