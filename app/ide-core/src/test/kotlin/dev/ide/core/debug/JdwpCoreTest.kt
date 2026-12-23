package dev.ide.core.debug

import java.io.DataInputStream
import java.io.DataOutputStream
import java.net.InetAddress
import java.net.ServerSocket
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference
import kotlin.concurrent.thread
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

class JdwpCoreTest {

    @Test
    fun jdwpPacketCodecRoundTripsCommandsAndReplies() {
        val sizes = JdwpIdSizes(8, 8, 8, 8, 8)
        val loc = JdwpLocation(1, 0x101L, 0x202L, 0x05L)
        val payload = JdwpWriter()
            .writeByte(JdwpProtocol.EK_BREAKPOINT.toInt())
            .writeByte(JdwpProtocol.SUSPEND_ALL.toInt())
            .writeInt(1)
            .writeByte(JdwpProtocol.MOD_LOCATION_ONLY.toInt())
            .writeLocation(loc, sizes)
            .toByteArray()
        val encoded = JdwpProtocol.encodeCommand(42, JdwpProtocol.CS_EVENT_REQUEST, JdwpProtocol.ER_SET, payload)
        val pkt = JdwpProtocol.readPacket(DataInputStream(encoded.inputStream())) as JdwpPacket.Command
        assertEquals(42, pkt.id)
        assertEquals(JdwpProtocol.CS_EVENT_REQUEST, pkt.commandSet)
        assertEquals(JdwpProtocol.ER_SET, pkt.command)

        val r = JdwpReader(pkt.payload)
        assertEquals(JdwpProtocol.EK_BREAKPOINT, r.readByte())
        assertEquals(JdwpProtocol.SUSPEND_ALL, r.readByte())
        assertEquals(1, r.readInt())
        assertEquals(JdwpProtocol.MOD_LOCATION_ONLY, r.readByte())
        assertEquals(loc, r.readLocation(sizes))
    }

    @Test
    fun jdwpSessionAttachesSetsBreakpointInspectsVariablesAndStepsOverLoopback() {
        val ss = ServerSocket(0, 1, InetAddress.getLoopbackAddress())
        val pausedLatch = CountDownLatch(1)
        val steppedLatch = CountDownLatch(1)
        val pausedRef = AtomicReference<JdwpPauseEvent?>()
        val steppedRef = AtomicReference<JdwpPauseEvent?>()

        val server = thread(isDaemon = true) {
            ss.use { srv ->
                srv.accept().use { sock ->
                    val inp = DataInputStream(sock.getInputStream())
                    val out = DataOutputStream(sock.getOutputStream())
                    JdwpProtocol.readHandshake(inp)
                    JdwpProtocol.writeHandshake(out)

                    val sizes = JdwpIdSizes(8, 8, 8, 8, 8)
                    val clsId = 0x1001L
                    val methId = 0x2001L
                    val threadId = 0x3001L
                    val frameId = 0x4001L
                    val strObjId = 0x5001L
                    var bpReqId = 0
                    var stepReqId = 0
                    var currentCodeIndex = 0L

                    fun sendReply(id: Int, payload: ByteArray = ByteArray(0), err: Short = JdwpProtocol.ERR_NONE) {
                        synchronized(out) {
                            out.write(JdwpProtocol.encodeReply(id, err, payload))
                            out.flush()
                        }
                    }

                    fun sendEvent(kind: Byte, reqId: Int, codeIndex: Long) {
                        val ev = JdwpWriter()
                            .writeByte(JdwpProtocol.SUSPEND_ALL.toInt())
                            .writeInt(1)
                            .writeByte(kind.toInt())
                            .writeInt(reqId)
                            .writeId(threadId, sizes.objectIdSize)
                            .writeLocation(JdwpLocation(1, clsId, methId, codeIndex), sizes)
                            .toByteArray()
                        synchronized(out) {
                            out.write(JdwpProtocol.encodeCommand(9000 + reqId, JdwpProtocol.CS_EVENT, JdwpProtocol.EVENT_COMPOSITE, ev))
                            out.flush()
                        }
                    }

                    while (true) {
                        val pkt = runCatching { JdwpProtocol.readPacket(inp) }.getOrNull() ?: break
                        if (pkt !is JdwpPacket.Command) continue
                        val reader = JdwpReader(pkt.payload)
                        when (pkt.commandSet to pkt.command) {
                            JdwpProtocol.CS_VIRTUAL_MACHINE to JdwpProtocol.VM_ID_SIZES -> {
                                val p = JdwpWriter().writeInt(8).writeInt(8).writeInt(8).writeInt(8).writeInt(8).toByteArray()
                                sendReply(pkt.id, p)
                            }
                            JdwpProtocol.CS_VIRTUAL_MACHINE to JdwpProtocol.VM_VERSION -> {
                                val p = JdwpWriter().writeString("ART 15").writeInt(17).writeInt(0).writeString("15").writeString("Dalvik").toByteArray()
                                sendReply(pkt.id, p)
                            }
                            JdwpProtocol.CS_VIRTUAL_MACHINE to JdwpProtocol.VM_ALL_CLASSES_WITH_GENERIC -> {
                                val p = JdwpWriter().writeInt(1)
                                    .writeByte(1).writeId(clsId, 8).writeString("Lcom/acme/app/MainActivity;").writeString("").writeInt(7)
                                    .toByteArray()
                                sendReply(pkt.id, p)
                            }
                            JdwpProtocol.CS_REFERENCE_TYPE to JdwpProtocol.RT_SOURCE_FILE -> {
                                sendReply(pkt.id, JdwpWriter().writeString("MainActivity.kt").toByteArray())
                            }
                            JdwpProtocol.CS_REFERENCE_TYPE to JdwpProtocol.RT_METHODS -> {
                                val p = JdwpWriter().writeInt(1)
                                    .writeId(methId, 8).writeString("onCreate").writeString("()V").writeInt(1)
                                    .toByteArray()
                                sendReply(pkt.id, p)
                            }
                            JdwpProtocol.CS_METHOD to JdwpProtocol.METHOD_LINE_TABLE -> {
                                val p = JdwpWriter().writeLong(0).writeLong(10)
                                    .writeInt(2)
                                    .writeLong(0).writeInt(12)
                                    .writeLong(4).writeInt(13)
                                    .toByteArray()
                                sendReply(pkt.id, p)
                            }
                            JdwpProtocol.CS_METHOD to JdwpProtocol.METHOD_VARIABLE_TABLE_WITH_GENERIC -> {
                                val p = JdwpWriter().writeInt(1).writeInt(2)
                                    .writeLong(0).writeString("count").writeString("I").writeString("").writeInt(10).writeInt(1)
                                    .writeLong(0).writeString("msg").writeString("Ljava/lang/String;").writeString("").writeInt(10).writeInt(2)
                                    .toByteArray()
                                sendReply(pkt.id, p)
                            }
                            JdwpProtocol.CS_EVENT_REQUEST to JdwpProtocol.ER_SET -> {
                                val kind = reader.readByte()
                                if (kind == JdwpProtocol.EK_CLASS_PREPARE) {
                                    sendReply(pkt.id, JdwpWriter().writeInt(10).toByteArray())
                                } else if (kind == JdwpProtocol.EK_BREAKPOINT) {
                                    bpReqId = 11
                                    currentCodeIndex = 0L
                                    sendReply(pkt.id, JdwpWriter().writeInt(bpReqId).toByteArray())
                                    sendEvent(JdwpProtocol.EK_BREAKPOINT, bpReqId, currentCodeIndex)
                                } else if (kind == JdwpProtocol.EK_SINGLE_STEP) {
                                    stepReqId = 12
                                    sendReply(pkt.id, JdwpWriter().writeInt(stepReqId).toByteArray())
                                } else {
                                    sendReply(pkt.id, JdwpWriter().writeInt(99).toByteArray())
                                }
                            }
                            JdwpProtocol.CS_THREAD_REFERENCE to JdwpProtocol.THREAD_NAME -> {
                                sendReply(pkt.id, JdwpWriter().writeString("main").toByteArray())
                            }
                            JdwpProtocol.CS_THREAD_REFERENCE to JdwpProtocol.THREAD_FRAMES -> {
                                val p = JdwpWriter().writeInt(1)
                                    .writeId(frameId, 8)
                                    .writeLocation(JdwpLocation(1, clsId, methId, currentCodeIndex), sizes)
                                    .toByteArray()
                                sendReply(pkt.id, p)
                            }
                            JdwpProtocol.CS_STACK_FRAME to JdwpProtocol.SF_GET_VALUES -> {
                                val p = JdwpWriter().writeInt(2)
                                    .writeByte(JdwpProtocol.TAG_INT).writeInt(7)
                                    .writeByte(JdwpProtocol.TAG_STRING).writeId(strObjId, 8)
                                    .toByteArray()
                                sendReply(pkt.id, p)
                            }
                            JdwpProtocol.CS_STACK_FRAME to JdwpProtocol.SF_THIS_OBJECT -> {
                                sendReply(pkt.id, JdwpWriter().writeByte(JdwpProtocol.TAG_OBJECT).writeId(0L, 8).toByteArray())
                            }
                            JdwpProtocol.CS_STRING_REFERENCE to JdwpProtocol.STR_VALUE -> {
                                sendReply(pkt.id, JdwpWriter().writeString("hello-rebyb").toByteArray())
                            }
                            JdwpProtocol.CS_VIRTUAL_MACHINE to JdwpProtocol.VM_RESUME -> {
                                sendReply(pkt.id)
                                if (stepReqId != 0) {
                                    val sid = stepReqId
                                    stepReqId = 0
                                    currentCodeIndex = 4L
                                    sendEvent(JdwpProtocol.EK_SINGLE_STEP, sid, currentCodeIndex)
                                }
                            }
                            JdwpProtocol.CS_EVENT_REQUEST to JdwpProtocol.ER_CLEAR,
                            JdwpProtocol.CS_EVENT_REQUEST to JdwpProtocol.ER_CLEAR_ALL_BREAKPOINTS,
                            JdwpProtocol.CS_VIRTUAL_MACHINE to JdwpProtocol.VM_DISPOSE -> {
                                sendReply(pkt.id)
                            }
                            else -> sendReply(pkt.id)
                        }
                    }
                }
            }
        }

        java.net.Socket("127.0.0.1", ss.localPort).use { sock ->
            val listener = object : JdwpListener {
                override fun onPaused(event: JdwpPauseEvent) {
                    if (event.eventKind == JdwpProtocol.EK_BREAKPOINT) {
                        pausedRef.set(event)
                        pausedLatch.countDown()
                    } else if (event.eventKind == JdwpProtocol.EK_SINGLE_STEP) {
                        steppedRef.set(event)
                        steppedLatch.countDown()
                    }
                }
            }
            JdwpSession.attach(sock.getInputStream(), sock.getOutputStream(), listener).use { session ->
                assertTrue(session.setBreakpoint("app/src/main/java/com/acme/app/MainActivity.kt", 12))
                assertTrue(pausedLatch.await(5, TimeUnit.SECONDS))
                val paused = assertNotNull(pausedRef.get())
                assertEquals("main", paused.threadName)
                assertEquals(12, paused.frames.first().lineOneBased)
                val vars = session.getFrameVariables(paused.frames.first())
                assertEquals("7", vars.first { it.name == "count" }.value)
                assertEquals("\"hello-rebyb\"", vars.first { it.name == "msg" }.value)

                session.step(paused.threadId, JdwpProtocol.STEP_OVER)
                assertTrue(steppedLatch.await(5, TimeUnit.SECONDS))
                assertEquals(13, steppedRef.get()?.frames?.firstOrNull()?.lineOneBased)
            }
        }
        server.join(5_000)
    }
}
