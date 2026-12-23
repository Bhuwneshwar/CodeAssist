package dev.ide.core.adb

import org.bouncycastle.crypto.util.PrivateKeyFactory
import org.bouncycastle.tls.Certificate
import org.bouncycastle.tls.CertificateEntry
import org.bouncycastle.tls.CipherSuite
import org.bouncycastle.tls.DefaultTlsServer
import org.bouncycastle.tls.ProtocolVersion
import org.bouncycastle.tls.SignatureAndHashAlgorithm
import org.bouncycastle.tls.TlsCredentials
import org.bouncycastle.tls.TlsServerProtocol
import org.bouncycastle.tls.TlsUtils
import org.bouncycastle.tls.crypto.TlsCryptoParameters
import org.bouncycastle.tls.crypto.impl.bc.BcDefaultTlsCredentialedSigner
import org.bouncycastle.tls.crypto.impl.bc.BcTlsCertificate
import org.bouncycastle.tls.crypto.impl.bc.BcTlsCrypto
import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.DataInputStream
import java.math.BigInteger
import java.net.InetAddress
import java.net.ServerSocket
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.file.Files
import java.security.SecureRandom
import java.security.interfaces.RSAPublicKey
import java.util.Base64
import java.util.concurrent.atomic.AtomicReference
import javax.crypto.Cipher
import kotlin.concurrent.thread
import kotlin.io.path.createTempDirectory
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class AdbCoreTest {

    @Test
    fun adbKeyManagerPersistsEncodesAndSigns() {
        val dir = createTempDirectory("adb-key-test")
        try {
            val km1 = AdbKeyManager(dir)
            val pub1 = km1.publicKeyString()
            assertTrue(pub1.endsWith(" rebyb@codeassist"))
            val rawStruct = Base64.getDecoder().decode(pub1.substringBefore(' '))
            assertEquals(524, rawStruct.size)
            val buf = ByteBuffer.wrap(rawStruct).order(ByteOrder.LITTLE_ENDIAN)
            assertEquals(64, buf.int)
            val n0inv = buf.int.toLong() and 0xFFFFFFFFL
            val modLow32 = (km1.keyPair.public as RSAPublicKey).modulus.mod(BigInteger.ONE.shiftLeft(32))
            assertEquals(BigInteger.ONE.shiftLeft(32).subtract(BigInteger.ONE), modLow32.multiply(BigInteger.valueOf(n0inv)).mod(BigInteger.ONE.shiftLeft(32)))

            // Re-loading from the same directory must yield identical identity.
            val km2 = AdbKeyManager(dir)
            assertEquals(pub1, km2.publicKeyString())

            // Signed AUTH token verifies with public key.
            val token = ByteArray(20) { (it + 7).toByte() }
            val sig = km1.signToken(token)
            val verifyCipher = Cipher.getInstance("RSA/ECB/PKCS1Padding")
            verifyCipher.init(Cipher.DECRYPT_MODE, km1.keyPair.public)
            val recovered = verifyCipher.doFinal(sig)
            assertEquals(35, recovered.size)
            assertContentEquals(token, recovered.copyOfRange(15, 35))
        } finally {
            dir.toFile().deleteRecursively()
        }
    }

    @Test
    fun spake2MutualKeyAgreementAndMismatch() {
        val aliceName = "adb pair client".toByteArray()
        val bobName = "adb pair server".toByteArray()
        val password = "123456".toByteArray() + ByteArray(64) { (it * 3).toByte() }

        val alice = AdbSpake2(isAlice = true, myName = aliceName, theirName = bobName, password = password)
        val bob = AdbSpake2(isAlice = false, myName = bobName, theirName = aliceName, password = password)
        val msgA = alice.generateMessage()
        val msgB = bob.generateMessage()
        assertEquals(32, msgA.size)
        assertEquals(32, msgB.size)

        val secretA = alice.processMessage(msgB)
        val secretB = bob.processMessage(msgA)
        assertEquals(64, secretA.size)
        assertContentEquals(secretA, secretB)

        val wrongBob = AdbSpake2(isAlice = false, myName = bobName, theirName = aliceName, password = "wrong".toByteArray())
        val wrongMsg = wrongBob.generateMessage()
        assertFalse(alice.processMessage(wrongMsg).contentEquals(wrongBob.processMessage(msgA)))
    }

    @Test
    fun adbPairingRoundTripsAgainstMockTls13Server() {
        val dir = createTempDirectory("adb-pair-test")
        try {
            val clientKeys = AdbKeyManager(dir.resolve("client"))
            val serverKeys = AdbKeyManager(dir.resolve("server"))
            val pin = "482913"
            val receivedClientPub = AtomicReference<String?>()

            val ss = ServerSocket(0, 1, InetAddress.getLoopbackAddress())
            val serverThread = thread(isDaemon = true) {
                ss.use { srv ->
                    srv.accept().use { sock ->
                        val crypto = BcTlsCrypto(SecureRandom())
                        val tlsServerProto = TlsServerProtocol(sock.getInputStream(), sock.getOutputStream())
                        val privParam = PrivateKeyFactory.createKey(serverKeys.keyPair.private.encoded)
                        val exportedRef = AtomicReference<ByteArray?>()
                        val server = object : DefaultTlsServer(crypto) {
                            override fun getSupportedVersions(): Array<ProtocolVersion> = ProtocolVersion.TLSv13.only()
                            override fun getSupportedCipherSuites(): IntArray = intArrayOf(
                                CipherSuite.TLS_AES_128_GCM_SHA256,
                                CipherSuite.TLS_AES_256_GCM_SHA384,
                            )

                            override fun notifyHandshakeComplete() {
                                super.notifyHandshakeComplete()
                                exportedRef.set(context.exportKeyingMaterial("adb-label", null, 64))
                            }

                            override fun getCredentials(): TlsCredentials {
                                val certEntry = CertificateEntry(BcTlsCertificate(crypto, serverKeys.certificate.encoded), null)
                                val chain = Certificate(TlsUtils.EMPTY_BYTES, arrayOf(certEntry))
                                return BcDefaultTlsCredentialedSigner(
                                    TlsCryptoParameters(context),
                                    crypto,
                                    privParam,
                                    chain,
                                    SignatureAndHashAlgorithm.rsa_pss_rsae_sha256,
                                )
                            }
                        }
                        tlsServerProto.accept(server)
                        val inp = DataInputStream(tlsServerProto.inputStream)
                        val out = tlsServerProto.outputStream

                        val bob = AdbSpake2(
                            isAlice = false,
                            myName = "adb pair server".toByteArray(),
                            theirName = "adb pair client".toByteArray(),
                            password = pin.toByteArray() + exportedRef.get()!!,
                        )
                        val myMsg = bob.generateMessage()

                        val hdr1 = ByteArray(6).also { inp.readFully(it) }
                        val len1 = ByteBuffer.wrap(hdr1, 2, 4).order(ByteOrder.BIG_ENDIAN).int
                        val clientSpake = ByteArray(len1).also { inp.readFully(it) }
                        out.write(ByteBuffer.allocate(6 + myMsg.size).order(ByteOrder.BIG_ENDIAN).put(1).put(0).putInt(myMsg.size).put(myMsg).array())
                        out.flush()

                        val secret = bob.processMessage(clientSpake)
                        val aesKey = AdbPairingClient.hkdfSha256(secret, "adb pairing_auth aes-128-gcm key".toByteArray(), 16)

                        val hdr2 = ByteArray(6).also { inp.readFully(it) }
                        val len2 = ByteBuffer.wrap(hdr2, 2, 4).order(ByteOrder.BIG_ENDIAN).int
                        val encPeer = ByteArray(len2).also { inp.readFully(it) }
                        val decPeer = AdbPairingClient.gcmDecrypt(aesKey, 0L, encPeer)
                        val end = decPeer.indexOfFirstNul(1)
                        receivedClientPub.set(String(decPeer, 1, end - 1, Charsets.UTF_8))

                        val serverInfo = ByteArray(8192).apply {
                            this[0] = 1
                            val guid = "emulator-guid-123".toByteArray()
                            System.arraycopy(guid, 0, this, 1, guid.size)
                        }
                        val encServer = AdbPairingClient.gcmEncrypt(aesKey, 0L, serverInfo)
                        out.write(ByteBuffer.allocate(6 + encServer.size).order(ByteOrder.BIG_ENDIAN).put(1).put(1).putInt(encServer.size).put(encServer).array())
                        out.flush()
                        runCatching { tlsServerProto.close() }
                    }
                }
            }

            val res = AdbPairingClient.pair("127.0.0.1", ss.localPort, pin, clientKeys)
            serverThread.join(10_000)
            assertTrue(res.success, res.message)
            assertEquals("emulator-guid-123", res.peerGuid)
            assertEquals(clientKeys.publicKeyString(), receivedClientPub.get())
        } finally {
            dir.toFile().deleteRecursively()
        }
    }

    @Test
    fun adbClientExecutesShellAndSyncPushAgainstLoopbackServer() {
        val dir = createTempDirectory("adb-client-test")
        try {
            val keys = AdbKeyManager(dir)
            val apkFile = dir.resolve("test.apk")
            val apkContent = ByteArray(1024) { (it * 13).toByte() }
            Files.write(apkFile, apkContent)

            val receivedPush = AtomicReference<ByteArray?>()
            val ss = ServerSocket(0, 1, InetAddress.getLoopbackAddress())
            val serverThread = thread(isDaemon = true) {
                ss.use { srv ->
                    srv.accept().use { sock ->
                        val inp = DataInputStream(BufferedInputStream(sock.getInputStream()))
                        val out = BufferedOutputStream(sock.getOutputStream())
                        fun send(cmd: Int, a0: Int, a1: Int, payload: ByteArray) {
                            out.write(AdbClient.encodePacket(cmd, a0, a1, payload))
                            out.flush()
                        }

                        val cnxn = AdbClient.readPacket(inp)
                        assertEquals(AdbClient.A_CNXN, cnxn.command)
                        send(AdbClient.A_AUTH, 1, 0, ByteArray(20) { 0x42 })
                        val sig = AdbClient.readPacket(inp)
                        assertEquals(AdbClient.A_AUTH, sig.command)
                        assertEquals(2, sig.arg0)
                        send(AdbClient.A_CNXN, AdbClient.ADB_VERSION, AdbClient.ADB_MAX_DATA, "device::model=Pixel\u0000".toByteArray())

                        // Expect 2 streams: shell:echo ok, then sync:
                        val open1 = AdbClient.readPacket(inp)
                        assertEquals(AdbClient.A_OPEN, open1.command)
                        assertEquals("shell:echo ok", String(open1.payload).trimEnd('\u0000'))
                        send(AdbClient.A_OKAY, 99, open1.arg0, ByteArray(0))
                        send(AdbClient.A_WRTE, 99, open1.arg0, "ok\n".toByteArray())
                        assertEquals(AdbClient.A_OKAY, AdbClient.readPacket(inp).command)
                        send(AdbClient.A_CLSE, 99, open1.arg0, ByteArray(0))

                        val open2 = AdbClient.readPacket(inp)
                        assertEquals(AdbClient.A_OPEN, open2.command)
                        assertEquals("sync:", String(open2.payload).trimEnd('\u0000'))
                        send(AdbClient.A_OKAY, 100, open2.arg0, ByteArray(0))

                        val syncBytes = java.io.ByteArrayOutputStream()
                        while (true) {
                            val pkt = AdbClient.readPacket(inp)
                            if (pkt.command == AdbClient.A_CLSE) break
                            if (pkt.command == AdbClient.A_WRTE) {
                                syncBytes.write(pkt.payload)
                                send(AdbClient.A_OKAY, 100, open2.arg0, ByteArray(0))
                                val soFar = syncBytes.toByteArray()
                                if (soFar.size >= 8 && String(soFar, soFar.size - 8, 4) == "DONE") {
                                    send(AdbClient.A_WRTE, 100, open2.arg0, "OKAY\u0000\u0000\u0000\u0000".toByteArray())
                                    assertEquals(AdbClient.A_OKAY, AdbClient.readPacket(inp).command)
                                }
                            }
                        }
                        val all = syncBytes.toByteArray()
                        // Parse SEND <len> <spec>, DATA <len> <bytes>
                        val specLen = ByteBuffer.wrap(all, 4, 4).order(ByteOrder.LITTLE_ENDIAN).int
                        val dataPos = 8 + specLen
                        assertEquals("DATA", String(all, dataPos, 4))
                        val dataLen = ByteBuffer.wrap(all, dataPos + 4, 4).order(ByteOrder.LITTLE_ENDIAN).int
                        receivedPush.set(all.copyOfRange(dataPos + 8, dataPos + 8 + dataLen))
                    }
                }
            }

            AdbClient.connect("127.0.0.1", ss.localPort, keys).use { client ->
                assertEquals("device::model=Pixel", client.banner)
                assertEquals("ok\n", client.execShell("echo ok"))
                client.pushFile(apkFile, "/data/local/tmp/test.apk")
            }
            serverThread.join(10_000)
            assertContentEquals(apkContent, receivedPush.get())
        } finally {
            dir.toFile().deleteRecursively()
        }
    }

    @Test
    fun adbStoreRoundTripsPersistedDevices() {
        val dir = createTempDirectory("adb-store-test")
        try {
            val store = AdbStore(dir)
            assertTrue(store.load().devices.isEmpty())
            val updated = store.update {
                it.copy(
                    silentInstallEnabled = false,
                    activeHost = "127.0.0.1",
                    activePort = 39812,
                    activeLabel = "Pixel 8",
                    devices = listOf(PersistedAdbDevice("dev1", "Pixel 8", "127.0.0.1", 39812, true)),
                )
            }
            val reloaded = AdbStore(dir).load()
            assertEquals(updated, reloaded)
        } finally {
            dir.toFile().deleteRecursively()
        }
    }

    private fun ByteArray.indexOfFirstNul(start: Int): Int {
        for (i in start until size) if (this[i] == 0.toByte()) return i
        return size
    }
}
