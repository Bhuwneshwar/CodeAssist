package dev.ide.core.debug

import java.io.Closeable
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.util.concurrent.CompletableFuture
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.thread
import kotlin.concurrent.withLock

data class JdwpClassInfo(
    val refTypeTag: Byte,
    val typeId: Long,
    val signature: String,
    val genericSignature: String,
    val status: Int,
) {
    val className: String get() = JdwpProtocol.signatureToClassName(signature)
    val simpleName: String get() = className.substringAfterLast('.')
    val packagePath: String get() = JdwpProtocol.classSignaturePackageHint(signature)
}

data class JdwpMethodInfo(
    val methodId: Long,
    val name: String,
    val signature: String,
    val modBits: Int,
)

data class JdwpLineEntry(val codeIndex: Long, val lineNumber: Int)

data class JdwpVarSlot(
    val codeIndex: Long,
    val name: String,
    val signature: String,
    val genericSignature: String,
    val length: Int,
    val slot: Int,
)

data class JdwpFieldInfo(
    val fieldId: Long,
    val name: String,
    val signature: String,
    val genericSignature: String,
    val modBits: Int,
) {
    val isStatic: Boolean get() = (modBits and 0x0008) != 0
}

data class JdwpStackFrame(
    val frameId: Long,
    val threadId: Long,
    val location: JdwpLocation,
    val className: String,
    val methodName: String,
    val sourceFile: String,
    val lineOneBased: Int,
)

data class JdwpVariable(
    val id: String,
    val name: String,
    val typeName: String,
    val value: String,
    val expandable: Boolean,
    val objectId: Long = 0L,
    val tag: Int = 0,
)

data class JdwpPauseEvent(
    val requestId: Int,
    val eventKind: Byte,
    val threadId: Long,
    val threadName: String,
    val location: JdwpLocation,
    val frames: List<JdwpStackFrame>,
)

interface JdwpListener {
    fun onPaused(event: JdwpPauseEvent) {}
    fun onResumed() {}
    fun onDisconnected(reason: String) {}
    fun onLog(message: String) {}
}

/**
 * High-level pure-JVM JDWP client managing a live debug session over arbitrary [InputStream]/[OutputStream]
 * streams (Wireless ADB `jdwp:<pid>` or loopback test sockets).
 */
class JdwpSession private constructor(
    private val input: DataInputStream,
    private val output: DataOutputStream,
    private val listener: JdwpListener,
    private val closeUnderlying: () -> Unit,
) : Closeable {

    private val writeLock = ReentrantLock()
    private val nextId = AtomicInteger(1)
    private val closed = AtomicBoolean(false)
    private val pendingReplies = ConcurrentHashMap<Int, CompletableFuture<JdwpPacket.Reply>>()
    private val eventQueue = CopyOnWriteArrayList<() -> Unit>()

    @Volatile var idSizes: JdwpIdSizes = JdwpIdSizes()
        private set
    @Volatile var vmDescription: String = ""
        private set

    // Cached VM metadata
    private val classesById = ConcurrentHashMap<Long, JdwpClassInfo>()
    private val sourceFileByClassId = ConcurrentHashMap<Long, String>()
    private val methodsByClassId = ConcurrentHashMap<Long, List<JdwpMethodInfo>>()
    private val linesByMethodKey = ConcurrentHashMap<String, List<JdwpLineEntry>>()
    private val varsByMethodKey = ConcurrentHashMap<String, List<JdwpVarSlot>>()

    // Active breakpoint & class-prepare requests
    private data class BreakpointKey(val filePath: String, val lineOneBased: Int)
    private data class BoundBreakpoint(val requestId: Int, val location: JdwpLocation)

    private val desiredBreakpoints = ConcurrentHashMap<BreakpointKey, Boolean>()
    private val boundBreakpoints = ConcurrentHashMap<BreakpointKey, MutableList<BoundBreakpoint>>()
    @Volatile private var classPrepareRequestId: Int? = null
    @Volatile private var activeStepRequestId: Int? = null

    private fun startReader() {
        thread(isDaemon = true, name = "jdwp-reader") {
            try {
                while (!closed.get()) {
                    val pkt = JdwpProtocol.readPacket(input)
                    when (pkt) {
                        is JdwpPacket.Reply -> pendingReplies.remove(pkt.id)?.complete(pkt)
                        is JdwpPacket.Command -> {
                            if (pkt.commandSet == JdwpProtocol.CS_EVENT && pkt.command == JdwpProtocol.EVENT_COMPOSITE) {
                                thread(isDaemon = true, name = "jdwp-event") {
                                    handleCompositeEvent(pkt.payload)
                                }
                            }
                        }
                    }
                }
            } catch (e: Exception) {
                if (!closed.get()) {
                    val msg = e.message ?: "JDWP transport closed"
                    closeWithReason(msg)
                }
            }
        }
    }

    private fun initialize() {
        idSizes = queryIdSizes()
        vmDescription = runCatching { queryVersion() }.getOrDefault("Android ART")
        refreshAllClasses()
        ensureClassPrepareListener()
    }

    private fun sendCommand(
        commandSet: Byte,
        command: Byte,
        payload: ByteArray = ByteArray(0),
        timeoutMs: Long = 10_000,
    ): JdwpPacket.Reply {
        check(!closed.get()) { "JDWP session closed" }
        val id = nextId.getAndIncrement()
        val future = CompletableFuture<JdwpPacket.Reply>()
        pendingReplies[id] = future
        val bytes = JdwpProtocol.encodeCommand(id, commandSet, command, payload)
        try {
            writeLock.withLock {
                if (closed.get()) throw IOException("JDWP session closed")
                output.write(bytes)
                output.flush()
            }
        } catch (e: Exception) {
            pendingReplies.remove(id)
            throw e
        }
        val reply = runCatching { future.get(timeoutMs, TimeUnit.MILLISECONDS) }
            .getOrElse {
                pendingReplies.remove(id)
                throw IOException("JDWP command $commandSet.$command timed out")
            }
        return reply
    }

    private fun queryIdSizes(): JdwpIdSizes {
        val reply = sendCommand(JdwpProtocol.CS_VIRTUAL_MACHINE, JdwpProtocol.VM_ID_SIZES)
        if (reply.errorCode != JdwpProtocol.ERR_NONE) throw IOException("IDSizes error ${reply.errorCode}")
        val r = JdwpReader(reply.payload)
        return JdwpIdSizes(
            fieldIdSize = r.readInt(),
            methodIdSize = r.readInt(),
            objectIdSize = r.readInt(),
            referenceTypeIdSize = r.readInt(),
            frameIdSize = r.readInt(),
        )
    }

    private fun queryVersion(): String {
        val reply = sendCommand(JdwpProtocol.CS_VIRTUAL_MACHINE, JdwpProtocol.VM_VERSION)
        if (reply.errorCode != JdwpProtocol.ERR_NONE) return "ART VM"
        val r = JdwpReader(reply.payload)
        val desc = r.readString()
        r.readInt() // jdwpMajor
        r.readInt() // jdwpMinor
        val vmVersion = r.readString()
        val vmName = r.readString()
        return "$vmName $vmVersion ($desc)".trim()
    }

    fun refreshAllClasses(): List<JdwpClassInfo> {
        val reply = sendCommand(JdwpProtocol.CS_VIRTUAL_MACHINE, JdwpProtocol.VM_ALL_CLASSES_WITH_GENERIC, timeoutMs = 15_000)
        if (reply.errorCode != JdwpProtocol.ERR_NONE) return classesById.values.toList()
        val r = JdwpReader(reply.payload)
        val count = r.readInt()
        val list = ArrayList<JdwpClassInfo>(count.coerceIn(0, 50_000))
        repeat(count) {
            val tag = r.readByte()
            val id = r.readId(idSizes.referenceTypeIdSize)
            val sig = r.readString()
            val gen = r.readString()
            val status = r.readInt()
            val info = JdwpClassInfo(tag, id, sig, gen, status)
            classesById[id] = info
            list += info
        }
        return list
    }

    private fun ensureClassPrepareListener() {
        if (classPrepareRequestId != null) return
        val w = JdwpWriter()
            .writeByte(JdwpProtocol.EK_CLASS_PREPARE.toInt())
            .writeByte(JdwpProtocol.SUSPEND_ALL.toInt())
            .writeInt(0) // listen to all class prepares so lazily opened Activities bind pending breakpoints
        val reply = runCatching { sendCommand(JdwpProtocol.CS_EVENT_REQUEST, JdwpProtocol.ER_SET, w.toByteArray()) }.getOrNull()
        if (reply != null && reply.errorCode == JdwpProtocol.ERR_NONE) {
            classPrepareRequestId = JdwpReader(reply.payload).readInt()
        }
    }

    fun setBreakpoint(filePath: String, lineOneBased: Int): Boolean {
        val key = BreakpointKey(filePath, lineOneBased)
        desiredBreakpoints[key] = true
        return bindBreakpointForKey(key, classesById.values)
    }

    fun removeBreakpoint(filePath: String, lineOneBased: Int) {
        val key = BreakpointKey(filePath, lineOneBased)
        desiredBreakpoints.remove(key)
        val existing = boundBreakpoints.remove(key).orEmpty()
        for (bp in existing) {
            clearEventRequest(JdwpProtocol.EK_BREAKPOINT, bp.requestId)
        }
    }

    fun syncBreakpoints(specs: List<Pair<String, Int>>) {
        val target = specs.map { BreakpointKey(it.first, it.second) }.toSet()
        for (old in desiredBreakpoints.keys.toList()) {
            if (old !in target) removeBreakpoint(old.filePath, old.lineOneBased)
        }
        for (bp in target) {
            if (!desiredBreakpoints.containsKey(bp)) {
                setBreakpoint(bp.filePath, bp.lineOneBased)
            }
        }
    }

    private fun bindBreakpointForKey(key: BreakpointKey, candidatePool: Collection<JdwpClassInfo>): Boolean {
        val fileName = key.filePath.substringAfterLast('/').substringAfterLast('\\')
        val stem = fileName.substringBeforeLast('.')
        if (stem.isEmpty()) return false

        val normalizedPath = key.filePath.replace('\\', '/')
        val candidates = candidatePool.filter { info ->
            val simple = info.simpleName
            val topSimple = simple.substringBefore('$')
            // Ignore stdlib/android framework classes cleanly unless they specifically match the user's file stem
            !info.signature.startsWith("Ljava/") &&
                !info.signature.startsWith("Ljavax/") &&
                !info.signature.startsWith("Landroid/") &&
                !info.signature.startsWith("Landroidx/") &&
                !info.signature.startsWith("Lkotlin/") &&
                (topSimple.equals(stem, ignoreCase = true) || simple.startsWith("${stem}Kt", ignoreCase = true))
        }.filter { info ->
            val sf = getSourceFile(info.typeId)
            val sfMatch = sf.isEmpty() || sf.equals(fileName, ignoreCase = true)
            val pkg = info.packagePath
            val pathMatch = pkg.isEmpty() || "/$pkg/" in normalizedPath
            sfMatch && pathMatch
        }

        var anyBound = false
        for (cls in candidates) {
            val loc = findLineLocation(cls, key.lineOneBased) ?: continue
            val existing = boundBreakpoints.getOrPut(key) { CopyOnWriteArrayList() }
            if (existing.any { it.location == loc }) {
                anyBound = true
                continue
            }
            val reqId = sendLocationBreakpoint(loc)
            if (reqId != null) {
                existing += BoundBreakpoint(reqId, loc)
                anyBound = true
                listener.onLog("Breakpoint bound at ${cls.simpleName}:${key.lineOneBased}")
            }
        }
        return anyBound
    }

    private fun sendLocationBreakpoint(loc: JdwpLocation): Int? {
        val w = JdwpWriter()
            .writeByte(JdwpProtocol.EK_BREAKPOINT.toInt())
            .writeByte(JdwpProtocol.SUSPEND_ALL.toInt())
            .writeInt(1)
            .writeByte(JdwpProtocol.MOD_LOCATION_ONLY.toInt())
            .writeLocation(loc, idSizes)
        val reply = runCatching { sendCommand(JdwpProtocol.CS_EVENT_REQUEST, JdwpProtocol.ER_SET, w.toByteArray()) }.getOrNull()
            ?: return null
        if (reply.errorCode != JdwpProtocol.ERR_NONE) return null
        return JdwpReader(reply.payload).readInt()
    }

    private fun clearEventRequest(eventKind: Byte, requestId: Int) {
        val w = JdwpWriter().writeByte(eventKind.toInt()).writeInt(requestId)
        runCatching { sendCommand(JdwpProtocol.CS_EVENT_REQUEST, JdwpProtocol.ER_CLEAR, w.toByteArray(), timeoutMs = 3_000) }
    }

    private fun getClassInfo(classId: Long): JdwpClassInfo? {
        classesById[classId]?.let { return it }
        val w = JdwpWriter().writeId(classId, idSizes.referenceTypeIdSize)
        val reply = runCatching { sendCommand(JdwpProtocol.CS_REFERENCE_TYPE, JdwpProtocol.RT_SIGNATURE, w.toByteArray()) }.getOrNull()
            ?: return null
        if (reply.errorCode != JdwpProtocol.ERR_NONE) return null
        val sig = JdwpReader(reply.payload).readString()
        val info = JdwpClassInfo(1, classId, sig, "", 7)
        classesById[classId] = info
        return info
    }

    private fun getSourceFile(classId: Long): String {
        sourceFileByClassId[classId]?.let { return it }
        val w = JdwpWriter().writeId(classId, idSizes.referenceTypeIdSize)
        val reply = runCatching { sendCommand(JdwpProtocol.CS_REFERENCE_TYPE, JdwpProtocol.RT_SOURCE_FILE, w.toByteArray()) }.getOrNull()
            ?: return ""
        val sf = if (reply.errorCode == JdwpProtocol.ERR_NONE) JdwpReader(reply.payload).readString() else ""
        sourceFileByClassId[classId] = sf
        return sf
    }

    private fun getMethods(classId: Long): List<JdwpMethodInfo> {
        methodsByClassId[classId]?.let { return it }
        val w = JdwpWriter().writeId(classId, idSizes.referenceTypeIdSize)
        val reply = runCatching { sendCommand(JdwpProtocol.CS_REFERENCE_TYPE, JdwpProtocol.RT_METHODS, w.toByteArray()) }.getOrNull()
            ?: return emptyList()
        if (reply.errorCode != JdwpProtocol.ERR_NONE) return emptyList()
        val r = JdwpReader(reply.payload)
        val count = r.readInt()
        val out = ArrayList<JdwpMethodInfo>(count.coerceIn(0, 4096))
        repeat(count) {
            out += JdwpMethodInfo(
                methodId = r.readId(idSizes.methodIdSize),
                name = r.readString(),
                signature = r.readString(),
                modBits = r.readInt(),
            )
        }
        methodsByClassId[classId] = out
        return out
    }

    private fun getLineTable(classId: Long, methodId: Long): List<JdwpLineEntry> {
        val cacheKey = "$classId:$methodId"
        linesByMethodKey[cacheKey]?.let { return it }
        val w = JdwpWriter().writeId(classId, idSizes.referenceTypeIdSize).writeId(methodId, idSizes.methodIdSize)
        val reply = runCatching { sendCommand(JdwpProtocol.CS_METHOD, JdwpProtocol.METHOD_LINE_TABLE, w.toByteArray()) }.getOrNull()
            ?: return emptyList()
        if (reply.errorCode != JdwpProtocol.ERR_NONE) return emptyList()
        val r = JdwpReader(reply.payload)
        r.readLong() // start
        r.readLong() // end
        val count = r.readInt()
        val entries = ArrayList<JdwpLineEntry>(count.coerceIn(0, 8192))
        repeat(count) {
            entries += JdwpLineEntry(codeIndex = r.readLong(), lineNumber = r.readInt())
        }
        linesByMethodKey[cacheKey] = entries
        return entries
    }

    private fun findLineLocation(cls: JdwpClassInfo, targetLine: Int): JdwpLocation? {
        for (m in getMethods(cls.typeId)) {
            val table = getLineTable(cls.typeId, m.methodId)
            val exact = table.firstOrNull { it.lineNumber == targetLine }
            if (exact != null) {
                return JdwpLocation(cls.refTypeTag, cls.typeId, m.methodId, exact.codeIndex)
            }
        }
        return null
    }

    private fun lineForCodeIndex(classId: Long, methodId: Long, index: Long): Int {
        val table = getLineTable(classId, methodId)
        if (table.isEmpty()) return -1
        var bestLine = table.first().lineNumber
        for (entry in table) {
            if (entry.codeIndex <= index) bestLine = entry.lineNumber
            else break
        }
        return bestLine
    }

    fun getVariableTable(classId: Long, methodId: Long): List<JdwpVarSlot> {
        val key = "$classId:$methodId"
        varsByMethodKey[key]?.let { return it }
        val w = JdwpWriter().writeId(classId, idSizes.referenceTypeIdSize).writeId(methodId, idSizes.methodIdSize)
        var reply = runCatching { sendCommand(JdwpProtocol.CS_METHOD, JdwpProtocol.METHOD_VARIABLE_TABLE_WITH_GENERIC, w.toByteArray()) }.getOrNull()
        var generic = true
        if (reply == null || reply.errorCode != JdwpProtocol.ERR_NONE) {
            generic = false
            reply = runCatching { sendCommand(JdwpProtocol.CS_METHOD, JdwpProtocol.METHOD_VARIABLE_TABLE, w.toByteArray()) }.getOrNull()
        }
        if (reply == null || reply.errorCode != JdwpProtocol.ERR_NONE) return emptyList()
        val r = JdwpReader(reply.payload)
        r.readInt() // argCnt
        val slots = r.readInt()
        val out = ArrayList<JdwpVarSlot>(slots.coerceIn(0, 512))
        repeat(slots) {
            val codeIdx = r.readLong()
            val name = r.readString()
            val sig = r.readString()
            val genSig = if (generic) r.readString() else ""
            val len = r.readInt()
            val slot = r.readInt()
            out += JdwpVarSlot(codeIdx, name, sig, genSig, len, slot)
        }
        varsByMethodKey[key] = out
        return out
    }

    private fun threadName(threadId: Long): String {
        val w = JdwpWriter().writeId(threadId, idSizes.objectIdSize)
        val reply = runCatching { sendCommand(JdwpProtocol.CS_THREAD_REFERENCE, JdwpProtocol.THREAD_NAME, w.toByteArray()) }.getOrNull()
            ?: return "thread-$threadId"
        return if (reply.errorCode == JdwpProtocol.ERR_NONE) JdwpReader(reply.payload).readString() else "thread-$threadId"
    }

    fun getFrames(threadId: Long, maxFrames: Int = 32): List<JdwpStackFrame> {
        val w = JdwpWriter().writeId(threadId, idSizes.objectIdSize).writeInt(0).writeInt(maxFrames)
        val reply = runCatching { sendCommand(JdwpProtocol.CS_THREAD_REFERENCE, JdwpProtocol.THREAD_FRAMES, w.toByteArray()) }.getOrNull()
            ?: return emptyList()
        if (reply.errorCode != JdwpProtocol.ERR_NONE) return emptyList()
        val r = JdwpReader(reply.payload)
        val count = r.readInt()
        val frames = ArrayList<JdwpStackFrame>(count.coerceIn(0, maxFrames))
        repeat(count) {
            val frameId = r.readId(idSizes.frameIdSize)
            val loc = r.readLocation(idSizes)
            val clsInfo = getClassInfo(loc.classId)
            val method = getMethods(loc.classId).firstOrNull { it.methodId == loc.methodId }
            val sf = getSourceFile(loc.classId)
            val line = lineForCodeIndex(loc.classId, loc.methodId, loc.index)
            frames += JdwpStackFrame(
                frameId = frameId,
                threadId = threadId,
                location = loc,
                className = clsInfo?.className ?: "class#${loc.classId}",
                methodName = method?.name ?: "method#${loc.methodId}",
                sourceFile = sf,
                lineOneBased = line,
            )
        }
        return frames
    }

    fun getFrameVariables(frame: JdwpStackFrame): List<JdwpVariable> {
        val out = ArrayList<JdwpVariable>()
        val loc = frame.location
        val slots = getVariableTable(loc.classId, loc.methodId)
            .filter { slot ->
                val end = if (slot.length <= 0) Long.MAX_VALUE else slot.codeIndex + slot.length
                loc.index in slot.codeIndex..end && slot.name != "this"
            }
            .distinctBy { it.slot }

        if (slots.isNotEmpty()) {
            val w = JdwpWriter()
                .writeId(frame.threadId, idSizes.objectIdSize)
                .writeId(frame.frameId, idSizes.frameIdSize)
                .writeInt(slots.size)
            for (s in slots) {
                w.writeInt(s.slot)
                w.writeByte(signatureTag(s.signature))
            }
            val reply = runCatching { sendCommand(JdwpProtocol.CS_STACK_FRAME, JdwpProtocol.SF_GET_VALUES, w.toByteArray()) }.getOrNull()
            if (reply != null && reply.errorCode == JdwpProtocol.ERR_NONE) {
                val r = JdwpReader(reply.payload)
                val count = minOf(r.readInt(), slots.size)
                for (i in 0 until count) {
                    val slot = slots[i]
                    val value = r.readTaggedValue(idSizes)
                    out += formatVariable("local:${slot.slot}:${slot.name}", slot.name, JdwpProtocol.signatureToClassName(slot.signature), value)
                }
            }
        }

        // Also inspect `this` so fields remain visible even when local variable tables are sparse.
        val thisW = JdwpWriter().writeId(frame.threadId, idSizes.objectIdSize).writeId(frame.frameId, idSizes.frameIdSize)
        val thisReply = runCatching { sendCommand(JdwpProtocol.CS_STACK_FRAME, JdwpProtocol.SF_THIS_OBJECT, thisW.toByteArray()) }.getOrNull()
        if (thisReply != null && thisReply.errorCode == JdwpProtocol.ERR_NONE) {
            val thisObj = JdwpReader(thisReply.payload).readTaggedValue(idSizes)
            if (thisObj is JdwpValue.ObjectRef && thisObj.objectId != 0L) {
                val cls = getClassInfo(loc.classId)?.simpleName ?: "this"
                out += JdwpVariable(
                    id = "this:${thisObj.objectId}",
                    name = "this",
                    typeName = cls,
                    value = "@${thisObj.objectId.toString(16)}",
                    expandable = true,
                    objectId = thisObj.objectId,
                    tag = thisObj.tag,
                )
            }
        }
        return out
    }

    fun inspectObjectChildren(objectId: Long, tag: Int, prefix: String): List<JdwpVariable> {
        if (objectId == 0L) return emptyList()
        if (tag == JdwpProtocol.TAG_ARRAY) {
            val lenW = JdwpWriter().writeId(objectId, idSizes.objectIdSize)
            val lenReply = runCatching { sendCommand(JdwpProtocol.CS_ARRAY_REFERENCE, JdwpProtocol.ARRAY_LENGTH, lenW.toByteArray()) }.getOrNull()
                ?: return emptyList()
            if (lenReply.errorCode != JdwpProtocol.ERR_NONE) return emptyList()
            val length = JdwpReader(lenReply.payload).readInt().coerceAtMost(50)
            if (length <= 0) return emptyList()
            val valW = JdwpWriter().writeId(objectId, idSizes.objectIdSize).writeInt(0).writeInt(length)
            val valReply = runCatching { sendCommand(JdwpProtocol.CS_ARRAY_REFERENCE, JdwpProtocol.ARRAY_GET_VALUES, valW.toByteArray()) }.getOrNull()
                ?: return emptyList()
            if (valReply.errorCode != JdwpProtocol.ERR_NONE) return emptyList()
            val r = JdwpReader(valReply.payload)
            val elemTag = r.readUByte()
            val cnt = r.readInt()
            val isObjTag = elemTag == JdwpProtocol.TAG_OBJECT || elemTag == JdwpProtocol.TAG_STRING ||
                elemTag == JdwpProtocol.TAG_ARRAY || elemTag == JdwpProtocol.TAG_THREAD ||
                elemTag == JdwpProtocol.TAG_THREAD_GROUP || elemTag == JdwpProtocol.TAG_CLASS_OBJECT ||
                elemTag == JdwpProtocol.TAG_CLASS_LOADER
            return (0 until cnt).map { idx ->
                val v = if (isObjTag) r.readTaggedValue(idSizes) else r.readUntaggedValue(elemTag, idSizes)
                formatVariable("$prefix[$idx]", "[$idx]", JdwpProtocol.signatureToClassName(elemTag.toChar().toString()), v)
            }
        }

        val typeW = JdwpWriter().writeId(objectId, idSizes.objectIdSize)
        val typeReply = runCatching { sendCommand(JdwpProtocol.CS_OBJECT_REFERENCE, JdwpProtocol.OBJ_REFERENCE_TYPE, typeW.toByteArray()) }.getOrNull()
            ?: return emptyList()
        if (typeReply.errorCode != JdwpProtocol.ERR_NONE) return emptyList()
        val tr = JdwpReader(typeReply.payload)
        tr.readByte() // refTypeTag
        val refTypeId = tr.readId(idSizes.referenceTypeIdSize)

        val fields = getInstanceFields(refTypeId)
        if (fields.isEmpty()) return emptyList()
        val valW = JdwpWriter().writeId(objectId, idSizes.objectIdSize).writeInt(fields.size)
        for (f in fields) valW.writeId(f.fieldId, idSizes.fieldIdSize)
        val valReply = runCatching { sendCommand(JdwpProtocol.CS_OBJECT_REFERENCE, JdwpProtocol.OBJ_GET_VALUES, valW.toByteArray()) }.getOrNull()
            ?: return emptyList()
        if (valReply.errorCode != JdwpProtocol.ERR_NONE) return emptyList()
        val vr = JdwpReader(valReply.payload)
        val count = minOf(vr.readInt(), fields.size)
        return (0 until count).map { i ->
            val field = fields[i]
            val v = vr.readTaggedValue(idSizes)
            formatVariable("$prefix.${field.name}", field.name, JdwpProtocol.signatureToClassName(field.signature), v)
        }
    }

    /** Evaluates `varName` or `varName.field.subField` against [frame]'s locals and `this`. */
    fun evaluateWatch(frame: JdwpStackFrame, expression: String): Pair<String, String> {
        val parts = expression.trim().split('.').filter { it.isNotEmpty() }
        if (parts.isEmpty()) return "" to "void"
        val vars = getFrameVariables(frame)
        var current = vars.firstOrNull { it.name == parts[0] }
        if (current == null && parts[0] != "this") {
            val thisVar = vars.firstOrNull { it.name == "this" }
            if (thisVar != null) {
                current = inspectObjectChildren(thisVar.objectId, thisVar.tag, "this")
                    .firstOrNull { it.name == parts[0] }
            }
        }
        if (current == null) return "<not found>" to "?"
        for (idx in 1 until parts.size) {
            if (!current.expandable || current.objectId == 0L) return "<cannot dereference ${parts[idx]}>" to "?"
            current = inspectObjectChildren(current.objectId, current.tag, current.id)
                .firstOrNull { it.name == parts[idx] } ?: return "<field '${parts[idx]}' not found>" to "?"
        }
        return current.value to current.typeName
    }

    private fun getInstanceFields(refTypeId: Long): List<JdwpFieldInfo> {
        val w = JdwpWriter().writeId(refTypeId, idSizes.referenceTypeIdSize)
        var reply = runCatching { sendCommand(JdwpProtocol.CS_REFERENCE_TYPE, JdwpProtocol.RT_FIELDS_WITH_GENERIC, w.toByteArray()) }.getOrNull()
        var generic = true
        if (reply == null || reply.errorCode != JdwpProtocol.ERR_NONE) {
            generic = false
            reply = runCatching { sendCommand(JdwpProtocol.CS_REFERENCE_TYPE, JdwpProtocol.RT_FIELDS, w.toByteArray()) }.getOrNull()
        }
        if (reply == null || reply.errorCode != JdwpProtocol.ERR_NONE) return emptyList()
        val r = JdwpReader(reply.payload)
        val count = r.readInt()
        val out = ArrayList<JdwpFieldInfo>(count.coerceIn(0, 256))
        repeat(count) {
            val fid = r.readId(idSizes.fieldIdSize)
            val name = r.readString()
            val sig = r.readString()
            val gen = if (generic) r.readString() else ""
            val mod = r.readInt()
            val info = JdwpFieldInfo(fid, name, sig, gen, mod)
            if (!info.isStatic) out += info
        }
        return out
    }

    private fun formatVariable(id: String, name: String, typeName: String, value: JdwpValue): JdwpVariable {
        if (value is JdwpValue.ObjectRef) {
            if (value.objectId == 0L) {
                return JdwpVariable(id, name, typeName, "null", expandable = false)
            }
            if (value.tag == JdwpProtocol.TAG_STRING) {
                val str = readStringValue(value.objectId)
                return JdwpVariable(id, name, "String", "\"$str\"", expandable = false, objectId = value.objectId, tag = value.tag)
            }
            val dynamicType = resolveObjectTypeName(value.objectId) ?: typeName
            val suffix = if (value.tag == JdwpProtocol.TAG_ARRAY) {
                val len = arrayLength(value.objectId)
                "$dynamicType[$len]"
            } else {
                "$dynamicType @${value.objectId.toString(16)}"
            }
            return JdwpVariable(id, name, dynamicType, suffix, expandable = true, objectId = value.objectId, tag = value.tag)
        }
        return JdwpVariable(id, name, typeName, value.displayValue, expandable = false, tag = value.tag)
    }

    private fun readStringValue(objectId: Long): String {
        val w = JdwpWriter().writeId(objectId, idSizes.objectIdSize)
        val reply = runCatching { sendCommand(JdwpProtocol.CS_STRING_REFERENCE, JdwpProtocol.STR_VALUE, w.toByteArray()) }.getOrNull()
            ?: return ""
        return if (reply.errorCode == JdwpProtocol.ERR_NONE) JdwpReader(reply.payload).readString() else ""
    }

    private fun resolveObjectTypeName(objectId: Long): String? {
        val w = JdwpWriter().writeId(objectId, idSizes.objectIdSize)
        val reply = runCatching { sendCommand(JdwpProtocol.CS_OBJECT_REFERENCE, JdwpProtocol.OBJ_REFERENCE_TYPE, w.toByteArray()) }.getOrNull()
            ?: return null
        if (reply.errorCode != JdwpProtocol.ERR_NONE) return null
        val r = JdwpReader(reply.payload)
        r.readByte()
        val refId = r.readId(idSizes.referenceTypeIdSize)
        return getClassInfo(refId)?.simpleName
    }

    private fun arrayLength(objectId: Long): Int {
        val w = JdwpWriter().writeId(objectId, idSizes.objectIdSize)
        val reply = runCatching { sendCommand(JdwpProtocol.CS_ARRAY_REFERENCE, JdwpProtocol.ARRAY_LENGTH, w.toByteArray()) }.getOrNull()
            ?: return 0
        return if (reply.errorCode == JdwpProtocol.ERR_NONE) JdwpReader(reply.payload).readInt() else 0
    }

    private fun signatureTag(sig: String): Int = when {
        sig.isEmpty() -> JdwpProtocol.TAG_OBJECT
        sig[0] == '[' -> JdwpProtocol.TAG_ARRAY
        sig[0] == 'L' -> if (sig == "Ljava/lang/String;") JdwpProtocol.TAG_STRING else JdwpProtocol.TAG_OBJECT
        else -> sig[0].code
    }

    fun step(threadId: Long, depth: Int) {
        activeStepRequestId?.let { clearEventRequest(JdwpProtocol.EK_SINGLE_STEP, it) }
        val w = JdwpWriter()
            .writeByte(JdwpProtocol.EK_SINGLE_STEP.toInt())
            .writeByte(JdwpProtocol.SUSPEND_ALL.toInt())
            .writeInt(2)
            .writeByte(JdwpProtocol.MOD_STEP.toInt())
            .writeId(threadId, idSizes.objectIdSize)
            .writeInt(JdwpProtocol.STEP_LINE)
            .writeInt(depth)
            .writeByte(JdwpProtocol.MOD_COUNT.toInt())
            .writeInt(1)
        val reply = sendCommand(JdwpProtocol.CS_EVENT_REQUEST, JdwpProtocol.ER_SET, w.toByteArray())
        if (reply.errorCode != JdwpProtocol.ERR_NONE) {
            throw IOException("JDWP step error ${reply.errorCode}")
        }
        activeStepRequestId = JdwpReader(reply.payload).readInt()
        resume()
    }

    fun suspendVm(): JdwpPauseEvent? {
        sendCommand(JdwpProtocol.CS_VIRTUAL_MACHINE, JdwpProtocol.VM_SUSPEND)
        val allReply = sendCommand(JdwpProtocol.CS_VIRTUAL_MACHINE, JdwpProtocol.VM_ALL_THREADS)
        if (allReply.errorCode != JdwpProtocol.ERR_NONE) return null
        val r = JdwpReader(allReply.payload)
        val count = r.readInt()
        var chosenThread = 0L
        var chosenName = "main"
        for (i in 0 until count) {
            val tid = r.readId(idSizes.objectIdSize)
            val name = threadName(tid)
            if (chosenThread == 0L || name == "main") {
                chosenThread = tid
                chosenName = name
                if (name == "main") break
            }
        }
        if (chosenThread == 0L) return null
        val frames = getFrames(chosenThread)
        val topLoc = frames.firstOrNull()?.location ?: JdwpLocation(1, 0L, 0L, 0L)
        val ev = JdwpPauseEvent(0, JdwpProtocol.EK_VM_START, chosenThread, chosenName, topLoc, frames)
        listener.onPaused(ev)
        return ev
    }

    fun resume() {
        runCatching { sendCommand(JdwpProtocol.CS_VIRTUAL_MACHINE, JdwpProtocol.VM_RESUME) }
        listener.onResumed()
    }

    private fun handleCompositeEvent(payload: ByteArray) {
        val r = JdwpReader(payload)
        val suspendPolicy = r.readByte()
        val count = r.readInt()
        var pauseCandidate: Triple<Int, Byte, Pair<Long, JdwpLocation>>? = null
        var vmDied = false
        val preparedClasses = ArrayList<JdwpClassInfo>()

        repeat(count) {
            val kind = r.readByte()
            val requestId = r.readInt()
            when (kind) {
                JdwpProtocol.EK_SINGLE_STEP, JdwpProtocol.EK_BREAKPOINT -> {
                    val threadId = r.readId(idSizes.objectIdSize)
                    val loc = r.readLocation(idSizes)
                    if (kind == JdwpProtocol.EK_SINGLE_STEP && activeStepRequestId == requestId) {
                        activeStepRequestId = null
                    }
                    pauseCandidate = Triple(requestId, kind, threadId to loc)
                }
                JdwpProtocol.EK_EXCEPTION -> {
                    val threadId = r.readId(idSizes.objectIdSize)
                    val loc = r.readLocation(idSizes)
                    r.readTaggedValue(idSizes) // exception object
                    r.readLocation(idSizes) // catch location
                    pauseCandidate = Triple(requestId, kind, threadId to loc)
                }
                JdwpProtocol.EK_CLASS_PREPARE -> {
                    r.readId(idSizes.objectIdSize) // thread
                    val refTypeTag = r.readByte()
                    val typeId = r.readId(idSizes.referenceTypeIdSize)
                    val sig = r.readString()
                    val status = r.readInt()
                    val info = JdwpClassInfo(refTypeTag, typeId, sig, "", status)
                    classesById[typeId] = info
                    preparedClasses += info
                }
                JdwpProtocol.EK_VM_START -> {
                    r.readId(idSizes.objectIdSize) // thread
                }
                JdwpProtocol.EK_VM_DEATH -> {
                    vmDied = true
                }
                else -> return@repeat
            }
        }

        if (vmDied) {
            closeWithReason("Target VM exited")
            return
        }

        if (preparedClasses.isNotEmpty() && desiredBreakpoints.isNotEmpty()) {
            for (bp in desiredBreakpoints.keys) {
                bindBreakpointForKey(bp, preparedClasses)
            }
        }

        val pause = pauseCandidate
        if (pause != null) {
            val (reqId, kind, threadLoc) = pause
            val (threadId, loc) = threadLoc
            val tName = threadName(threadId)
            val frames = getFrames(threadId)
            listener.onPaused(JdwpPauseEvent(reqId, kind, threadId, tName, loc, frames))
        } else if (suspendPolicy != JdwpProtocol.SUSPEND_NONE) {
            // Class-prepare or VM-start with SUSPEND_ALL shouldn't stall the target app unless requested.
            runCatching { sendCommand(JdwpProtocol.CS_VIRTUAL_MACHINE, JdwpProtocol.VM_RESUME) }
        }
    }

    private fun closeWithReason(reason: String) {
        if (!closed.compareAndSet(false, true)) return
        pendingReplies.values.forEach { it.completeExceptionally(IOException(reason)) }
        pendingReplies.clear()
        runCatching { closeUnderlying() }
        listener.onDisconnected(reason)
    }

    override fun close() {
        if (closed.get()) return
        runCatching {
            activeStepRequestId?.let { clearEventRequest(JdwpProtocol.EK_SINGLE_STEP, it) }
            classPrepareRequestId?.let { clearEventRequest(JdwpProtocol.EK_CLASS_PREPARE, it) }
            sendCommand(JdwpProtocol.CS_EVENT_REQUEST, JdwpProtocol.ER_CLEAR_ALL_BREAKPOINTS, timeoutMs = 1_500)
            sendCommand(JdwpProtocol.CS_VIRTUAL_MACHINE, JdwpProtocol.VM_RESUME, timeoutMs = 1_500)
            sendCommand(JdwpProtocol.CS_VIRTUAL_MACHINE, JdwpProtocol.VM_DISPOSE, timeoutMs = 1_500)
        }
        closeWithReason("Debugger detached")
    }

    companion object {
        fun attach(
            input: InputStream,
            output: OutputStream,
            listener: JdwpListener,
            onClose: () -> Unit = {},
        ): JdwpSession {
            val din = DataInputStream(input)
            val dout = DataOutputStream(output)
            JdwpProtocol.writeHandshake(dout)
            JdwpProtocol.readHandshake(din)
            val session = JdwpSession(din, dout, listener, onClose)
            session.startReader()
            session.initialize()
            return session
        }
    }
}
