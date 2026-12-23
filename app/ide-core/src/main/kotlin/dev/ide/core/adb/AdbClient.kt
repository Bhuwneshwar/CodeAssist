package dev.ide.core.adb

import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.Closeable
import java.io.DataInputStream
import java.io.EOFException
import java.io.IOException
import java.net.InetSocketAddress
import java.net.Socket
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.BlockingQueue
import java.util.concurrent.CompletableFuture
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.locks.ReentrantLock
import javax.net.ssl.SSLSocket
import kotlin.concurrent.thread
import kotlin.concurrent.withLock

/**
 * Pure-JVM ADB protocol transport client supporting both Android 11+ Wireless Debugging (`A_STLS` TLS
 * upgrade) and legacy TCP debugging (`A_AUTH` RSA token signature / public-key prompt).
 */
class AdbClient private constructor(
    private var socket: Socket,
    val banner: String,
    val maxData: Int,
) : Closeable {

    private var rawOut = BufferedOutputStream(socket.getOutputStream(), 65536)
    private val writeLock = ReentrantLock()
    private val nextLocalId = AtomicInteger(1)
    private val streams = ConcurrentHashMap<Int, AdbStream>()
    private val closed = AtomicBoolean(false)
    @Volatile var disconnectReason: String? = null
        private set

    private var readerThread: Thread? = null

    private fun startReader(initialIn: DataInputStream) {
        readerThread = thread(isDaemon = true, name = "adb-reader") {
            try {
                while (!closed.get()) {
                    val pkt = readPacket(initialIn)
                    when (pkt.command) {
                        A_OKAY -> streams[pkt.arg1]?.onOkay(pkt.arg0)
                        A_WRTE -> {
                            val stream = streams[pkt.arg1]
                            if (stream != null) {
                                // Acknowledge receipt before waking consumer so follow-up writes/closes follow wire order.
                                sendPacket(A_OKAY, pkt.arg1, pkt.arg0, ByteArray(0))
                                stream.onData(pkt.payload)
                            }
                        }
                        A_CLSE -> {
                            streams.remove(pkt.arg1)?.onClose()
                        }
                    }
                }
            } catch (e: Exception) {
                if (!closed.get()) disconnectReason = e.message ?: "ADB connection closed"
            } finally {
                closed.set(true)
                streams.values.forEach { it.onClose() }
                streams.clear()
            }
        }
    }

    /** Opens a service stream (e.g. `shell:echo hi`, `shell:`, or `sync:`). */
    fun openStream(destination: String, timeoutMs: Int = 10_000): AdbStream {
        check(!closed.get()) { disconnectReason ?: "ADB client is closed" }
        val localId = nextLocalId.getAndIncrement()
        val stream = AdbStream(localId)
        streams[localId] = stream
        val destBytes = (destination.trimEnd('\u0000') + "\u0000").toByteArray(Charsets.UTF_8)
        sendPacket(A_OPEN, localId, 0, destBytes)
        if (!stream.awaitOpen(timeoutMs)) {
            streams.remove(localId)
            stream.onClose()
            throw IOException("Timed out opening ADB stream '$destination'")
        }
        return stream
    }

    /** Runs a non-interactive shell command, streaming decoded output chunks to [onOutput]. */
    fun execShell(command: String, onOutput: (String) -> Unit = {}): String {
        val out = StringBuilder()
        openStream("shell:$command").use { stream ->
            while (true) {
                val chunk = stream.readChunk(60_000) ?: break
                if (chunk.isEmpty()) continue
                val text = String(chunk, Charsets.UTF_8)
                out.append(text)
                onOutput(text)
            }
        }
        return out.toString()
    }

    /** Pushes [localFile] to [remotePath] (e.g. `/data/local/tmp/app.apk`) over ADB `sync:`. */
    fun pushFile(localFile: Path, remotePath: String, onProgress: (Long, Long) -> Unit = { _, _ -> }) {
        val total = Files.size(localFile)
        openStream("sync:").use { stream ->
            // Mode 33204 = S_IFREG | 0664 in decimal, matching AOSP file_sync_service.cpp.
            val specBytes = "$remotePath,33204".toByteArray(Charsets.UTF_8)
            val sendHdr = ByteBuffer.allocate(8 + specBytes.size).order(ByteOrder.LITTLE_ENDIAN).apply {
                put("SEND".toByteArray(Charsets.US_ASCII))
                putInt(specBytes.size)
                put(specBytes)
            }.array()
            stream.write(sendHdr)

            var sent = 0L
            val fileBuf = ByteArray(SYNC_CHUNK_SIZE)
            Files.newInputStream(localFile).use { input ->
                while (true) {
                    val read = input.read(fileBuf)
                    if (read <= 0) break
                    val dataPkt = ByteBuffer.allocate(8 + read).order(ByteOrder.LITTLE_ENDIAN).apply {
                        put("DATA".toByteArray(Charsets.US_ASCII))
                        putInt(read)
                        put(fileBuf, 0, read)
                    }.array()
                    stream.write(dataPkt)
                    sent += read
                    onProgress(sent, total)
                }
            }

            val mtimeSec = (Files.getLastModifiedTime(localFile).toMillis() / 1000L).toInt()
            val donePkt = ByteBuffer.allocate(8).order(ByteOrder.LITTLE_ENDIAN).apply {
                put("DONE".toByteArray(Charsets.US_ASCII))
                putInt(mtimeSec)
            }.array()
            stream.write(donePkt)

            val resp = stream.readExact(8, 30_000)
                ?: throw IOException("No sync status reply from adbd")
            val tag = String(resp, 0, 4, Charsets.US_ASCII)
            val arg = ByteBuffer.wrap(resp, 4, 4).order(ByteOrder.LITTLE_ENDIAN).int
            if (tag == "FAIL") {
                val msg = if (arg in 1..4096) stream.readExact(arg, 5_000)?.toString(Charsets.UTF_8) else null
                throw IOException("ADB sync push failed: ${msg ?: "unknown error"}")
            } else if (tag != "OKAY") {
                throw IOException("Unexpected ADB sync reply '$tag'")
            }

            val quit = ByteBuffer.allocate(8).order(ByteOrder.LITTLE_ENDIAN).apply {
                put("QUIT".toByteArray(Charsets.US_ASCII))
                putInt(0)
            }.array()
            runCatching { stream.write(quit) }
        }
    }

    /** Installs [apk] cleanly on the connected target via `sync:` + `pm install -r -t`. */
    fun installApk(apk: Path, log: (String) -> Unit): Boolean {
        val safeName = apk.fileName.toString().replace(Regex("[^A-Za-z0-9._-]"), "_")
        val remote = "/data/local/tmp/rebyb_${System.currentTimeMillis()}_$safeName"
        log("Pushing ${apk.fileName} via Wireless ADB…")
        pushFile(apk, remote)
        return try {
            log("Installing on device (pm install -r -t)…")
            val out = execShell("pm install -r -t \"$remote\"") { text ->
                text.lines().map { it.trim() }.filter { it.isNotEmpty() }.forEach { log("  $it") }
            }
            if ("Success" in out) {
                true
            } else {
                log("ADB install failed: ${out.trim().ifEmpty { "no output" }}")
                false
            }
        } finally {
            runCatching { execShell("rm -f \"$remote\"") }
        }
    }

    fun isConnected(): Boolean = !closed.get() && socket.isConnected && !socket.isClosed

    /** Opens a stream (such as `jdwp:<pid>`) wrapped as blocking [InputStream]/[OutputStream] for JDWP attach. */
    fun openStreamAsStreams(destination: String, timeoutMs: Int = 10_000): Pair<java.io.InputStream, java.io.OutputStream> {
        val stream = openStream(destination, timeoutMs)
        return stream.asInputStream() to stream.asOutputStream()
    }

    /** Queries currently running debuggable PIDs from `adbd`'s `track-jdwp` service. */
    fun queryJdwpPids(): List<Int> {
        return openStream("track-jdwp").use { stream ->
            val lenHex = stream.readExact(4, 3_000)?.toString(Charsets.US_ASCII) ?: return emptyList()
            val len = lenHex.toIntOrNull(16) ?: return emptyList()
            if (len <= 0) return emptyList()
            val body = stream.readExact(len, 3_000)?.toString(Charsets.UTF_8) ?: return emptyList()
            body.lines().mapNotNull { it.trim().toIntOrNull() }
        }
    }

    override fun close() {
        if (!closed.compareAndSet(false, true)) return
        streams.values.forEach { it.onClose() }
        streams.clear()
        runCatching { rawOut.close() }
        runCatching { socket.close() }
    }

    private fun sendPacket(command: Int, arg0: Int, arg1: Int, payload: ByteArray) {
        val bytes = encodePacket(command, arg0, arg1, payload)
        writeLock.withLock {
            if (closed.get()) throw IOException(disconnectReason ?: "ADB connection closed")
            rawOut.write(bytes)
            rawOut.flush()
        }
    }

    inner class AdbStream(val localId: Int) : Closeable {
        @Volatile var remoteId: Int = 0
            private set
        private val opened = CompletableFuture<Boolean>()
        private val okaySignals = LinkedBlockingQueue<Unit>()
        private val inbound: BlockingQueue<ByteArray> = LinkedBlockingQueue()
        private val streamClosed = AtomicBoolean(false)
        private val buffered = ArrayDeque<Byte>()

        internal fun awaitOpen(timeoutMs: Int): Boolean =
            runCatching { opened.get(timeoutMs.toLong(), TimeUnit.MILLISECONDS) }.getOrDefault(false)

        internal fun onOkay(peerId: Int) {
            if (remoteId == 0 && peerId != 0) {
                remoteId = peerId
                opened.complete(true)
            } else {
                okaySignals.offer(Unit)
            }
        }

        internal fun onData(bytes: ByteArray) {
            if (!streamClosed.get() && bytes.isNotEmpty()) inbound.offer(bytes)
        }

        internal fun onClose() {
            streamClosed.set(true)
            opened.complete(false)
            okaySignals.offer(Unit)
            inbound.offer(EOF_MARKER)
        }

        fun write(data: ByteArray) {
            var offset = 0
            val chunkLimit = maxOf(4096, minOf(maxData, MAX_WRITE_CHUNK))
            while (offset < data.size) {
                check(!streamClosed.get() && !closed.get()) { "ADB stream closed" }
                val len = minOf(chunkLimit, data.size - offset)
                val slice = data.copyOfRange(offset, offset + len)
                sendPacket(A_WRTE, localId, remoteId, slice)
                // Wait for peer OKAY flow-control before queueing next WRTE.
                okaySignals.poll(30, TimeUnit.SECONDS)
                    ?: throw IOException("Timed out waiting for ADB OKAY on stream $localId")
                if (streamClosed.get() && offset + len < data.size) throw IOException("ADB stream closed during write")
                offset += len
            }
        }

        fun readChunk(timeoutMs: Long = 0L): ByteArray? {
            if (streamClosed.get() && inbound.isEmpty()) return null
            val item = if (timeoutMs > 0L) {
                inbound.poll(timeoutMs, TimeUnit.MILLISECONDS) ?: return ByteArray(0)
            } else {
                inbound.take()
            }
            return if (item === EOF_MARKER) null else item
        }

        fun readExact(count: Int, timeoutMs: Long): ByteArray? {
            val deadline = System.currentTimeMillis() + timeoutMs
            while (buffered.size < count) {
                val rem = (deadline - System.currentTimeMillis()).coerceAtLeast(1L)
                val chunk = readChunk(rem) ?: break
                for (b in chunk) buffered.addLast(b)
                if (System.currentTimeMillis() >= deadline && buffered.size < count) break
            }
            if (buffered.size < count) return null
            return ByteArray(count) { buffered.removeFirst() }
        }

        override fun close() {
            if (!streamClosed.compareAndSet(false, true)) return
            streams.remove(localId)
            inbound.offer(EOF_MARKER)
            okaySignals.offer(Unit)
            val peer = remoteId
            if (peer != 0 && !closed.get()) {
                runCatching { sendPacket(A_CLSE, localId, peer, ByteArray(0)) }
            }
        }

        fun asInputStream(): java.io.InputStream = object : java.io.InputStream() {
            private var cur: ByteArray = ByteArray(0)
            private var pos: Int = 0

            override fun read(): Int {
                val b = ByteArray(1)
                val n = read(b, 0, 1)
                return if (n < 0) -1 else b[0].toInt() and 0xFF
            }

            override fun read(b: ByteArray, off: Int, len: Int): Int {
                if (len == 0) return 0
                while (pos >= cur.size) {
                    val next = readChunk(0L) ?: return -1
                    if (next.isNotEmpty()) {
                        cur = next
                        pos = 0
                    }
                }
                val avail = minOf(len, cur.size - pos)
                System.arraycopy(cur, pos, b, off, avail)
                pos += avail
                return avail
            }

            override fun close() {
                this@AdbStream.close()
            }
        }

        fun asOutputStream(): java.io.OutputStream = object : java.io.OutputStream() {
            override fun write(b: Int) = this@AdbStream.write(byteArrayOf(b.toByte()))
            override fun write(b: ByteArray, off: Int, len: Int) {
                if (len <= 0) return
                this@AdbStream.write(b.copyOfRange(off, off + len))
            }
            override fun close() {
                this@AdbStream.close()
            }
        }
    }

    internal data class AdbPacket(
        val command: Int,
        val arg0: Int,
        val arg1: Int,
        val payload: ByteArray,
    )

    companion object {
        const val A_SYNC = 0x434e5953
        const val A_CNXN = 0x4e584e43
        const val A_OPEN = 0x4e45504f
        const val A_OKAY = 0x59414b4f
        const val A_CLSE = 0x45534c43
        const val A_WRTE = 0x45545257
        const val A_AUTH = 0x48545541
        const val A_STLS = 0x534c5453

        const val ADB_VERSION = 0x01000001
        const val ADB_MAX_DATA = 1024 * 1024
        const val STLS_VERSION_MIN = 0x01000000

        private const val AUTH_TOKEN = 1
        private const val AUTH_SIGNATURE = 2
        private const val AUTH_RSAPUBLICKEY = 3
        private const val SYNC_CHUNK_SIZE = 64 * 1024
        private const val MAX_WRITE_CHUNK = 256 * 1024
        private val EOF_MARKER = ByteArray(0)

        /** Connects to [host]:[port] over Wireless ADB (`STLS`) or TCP ADB, authenticates with [keys], and returns a live [AdbClient]. */
        fun connect(
            host: String,
            port: Int,
            keys: AdbKeyManager,
            useTlsHint: Boolean = true,
            timeoutMs: Int = 10_000,
            onAuthorizingPrompt: () -> Unit = {},
        ): AdbClient {
            val baseSocket = Socket()
            try {
                baseSocket.connect(InetSocketAddress(host, port), timeoutMs)
                baseSocket.soTimeout = timeoutMs

                var activeSocket: Socket = baseSocket
                var input = DataInputStream(BufferedInputStream(activeSocket.getInputStream()))
                var out = BufferedOutputStream(activeSocket.getOutputStream())

                fun sendDirect(cmd: Int, arg0: Int, arg1: Int, payload: ByteArray) {
                    out.write(encodePacket(cmd, arg0, arg1, payload))
                    out.flush()
                }

                // Omitting shell_v2 negotiates raw ADB shell streams that stream cleanly without framing headers.
                sendDirect(A_CNXN, ADB_VERSION, ADB_MAX_DATA, "host::\u0000".toByteArray(Charsets.UTF_8))

                var signatureSent = false
                while (true) {
                    val pkt = readPacket(input)
                    when (pkt.command) {
                        A_STLS -> {
                            sendDirect(A_STLS, STLS_VERSION_MIN, 0, ByteArray(0))
                            val sslSocket = keys.createTlsContext().socketFactory
                                .createSocket(activeSocket, host, port, true) as SSLSocket
                            sslSocket.useClientMode = true
                            sslSocket.soTimeout = timeoutMs
                            sslSocket.startHandshake()
                            activeSocket = sslSocket
                            input = DataInputStream(BufferedInputStream(activeSocket.getInputStream()))
                            out = BufferedOutputStream(activeSocket.getOutputStream())
                        }
                        A_AUTH -> {
                            if (pkt.arg0 != AUTH_TOKEN) throw IOException("Unsupported ADB AUTH type ${pkt.arg0}")
                            if (!signatureSent) {
                                signatureSent = true
                                sendDirect(A_AUTH, AUTH_SIGNATURE, 0, keys.signToken(pkt.payload))
                            } else {
                                onAuthorizingPrompt()
                                // Allow time for the user to tap "Allow" on the RSA prompt when legacy TCP is used.
                                activeSocket.soTimeout = 45_000
                                sendDirect(A_AUTH, AUTH_RSAPUBLICKEY, 0, keys.publicKeyWireBytes())
                            }
                        }
                        A_CNXN -> {
                            activeSocket.soTimeout = 0
                            val banner = String(pkt.payload, Charsets.UTF_8).trimEnd('\u0000')
                            val negotiatedMax = pkt.arg1.coerceIn(4096, ADB_MAX_DATA)
                            val client = AdbClient(activeSocket, banner, negotiatedMax)
                            client.startReader(input)
                            return client
                        }
                        else -> {
                            if (!useTlsHint) throw IOException("Unexpected ADB packet 0x${pkt.command.toString(16)}")
                            throw IOException("Unexpected ADB handshake command 0x${pkt.command.toString(16)}")
                        }
                    }
                }
            } catch (e: Exception) {
                runCatching { baseSocket.close() }
                throw e
            }
        }

        internal fun encodePacket(command: Int, arg0: Int, arg1: Int, payload: ByteArray): ByteArray {
            var crc = 0
            for (b in payload) crc += (b.toInt() and 0xFF)
            val buf = ByteBuffer.allocate(24 + payload.size).order(ByteOrder.LITTLE_ENDIAN)
            buf.putInt(command)
            buf.putInt(arg0)
            buf.putInt(arg1)
            buf.putInt(payload.size)
            buf.putInt(crc)
            buf.putInt(command.inv())
            buf.put(payload)
            return buf.array()
        }

        internal fun readPacket(input: DataInputStream): AdbPacket {
            val header = ByteArray(24)
            input.readFully(header)
            val buf = ByteBuffer.wrap(header).order(ByteOrder.LITTLE_ENDIAN)
            val command = buf.getInt()
            val arg0 = buf.getInt()
            val arg1 = buf.getInt()
            val len = buf.getInt()
            buf.getInt() // crc32 (ignored in modern ADB >= 0x01000001)
            val magic = buf.getInt()
            if (magic != command.inv()) throw EOFException("Corrupt ADB magic 0x${magic.toString(16)}")
            if (len < 0 || len > ADB_MAX_DATA * 2) throw EOFException("Invalid ADB payload size $len")
            val payload = ByteArray(len)
            input.readFully(payload)
            return AdbPacket(command, arg0, arg1, payload)
        }
    }
}
