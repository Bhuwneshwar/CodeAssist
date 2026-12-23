package dev.ide.core.adb

import org.bouncycastle.crypto.util.PrivateKeyFactory
import org.bouncycastle.tls.AbstractTlsAuthentication
import org.bouncycastle.tls.Certificate
import org.bouncycastle.tls.CertificateEntry
import org.bouncycastle.tls.CertificateRequest
import org.bouncycastle.tls.CipherSuite
import org.bouncycastle.tls.DefaultTlsClient
import org.bouncycastle.tls.ProtocolVersion
import org.bouncycastle.tls.SignatureAndHashAlgorithm
import org.bouncycastle.tls.TlsAuthentication
import org.bouncycastle.tls.TlsClientProtocol
import org.bouncycastle.tls.TlsCredentials
import org.bouncycastle.tls.TlsCryptoParameters
import org.bouncycastle.tls.TlsServerCertificate
import org.bouncycastle.tls.TlsUtils
import org.bouncycastle.tls.crypto.impl.bc.BcDefaultTlsCredentialedSigner
import org.bouncycastle.tls.crypto.impl.bc.BcTlsCertificate
import org.bouncycastle.tls.crypto.impl.bc.BcTlsCrypto
import java.io.DataInputStream
import java.io.EOFException
import java.io.OutputStream
import java.net.InetSocketAddress
import java.net.Socket
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.security.SecureRandom
import java.util.concurrent.atomic.AtomicReference
import javax.crypto.Cipher
import javax.crypto.Mac
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec

/**
 * Pure-JVM Android 11+ Wireless Debugging pairing client (`_adb-tls-pairing._tcp`).
 *
 * Connects over TLS 1.3 using BouncyCastle lightweight TLS (to invoke RFC 8446 `exportKeyingMaterial`), runs
 * BoringSSL-compatible SPAKE25519 with the 6-digit pairing code + exported TLS secret, and exchanges
 * AES-128-GCM encrypted [PeerInfo] carrying this IDE's ADB RSA public key.
 */
object AdbPairingClient {
    private const val PROTOCOL_VERSION: Byte = 1
    private const val PACKET_SPAKE2_MSG: Byte = 0
    private const val PACKET_PEER_INFO: Byte = 1
    private const val MAX_PAYLOAD_SIZE = 16384
    private const val PEER_INFO_SIZE = 8192
    private const val PEER_INFO_ADB_RSA_PUB_KEY: Byte = 0
    private const val EXPORT_LABEL = "adb-label"
    private const val EXPORT_LEN = 64
    private val HKDF_INFO = "adb pairing_auth aes-128-gcm key".toByteArray(Charsets.UTF_8)
    private val CLIENT_NAME = "adb pair client".toByteArray(Charsets.UTF_8)
    private val SERVER_NAME = "adb pair server".toByteArray(Charsets.UTF_8)

    data class PairResult(val success: Boolean, val peerGuid: String? = null, val message: String)

    /** Pairs with [host]:[port] using the 6-digit [pairingCode] and registers [keys]' public RSA identity. */
    fun pair(
        host: String,
        port: Int,
        pairingCode: String,
        keys: AdbKeyManager,
        timeoutMs: Int = 10_000,
    ): PairResult {
        val code = pairingCode.trim()
        if (code.isEmpty()) return PairResult(false, message = "Enter the 6-digit pairing code.")
        if (port !in 1..65535) return PairResult(false, message = "Pairing port must be between 1 and 65535.")

        val crypto = BcTlsCrypto(SecureRandom())
        val certHolder = keys.certificate
        val privParam = PrivateKeyFactory.createKey(keys.keyPair.private.encoded)
        val exportedRef = AtomicReference<ByteArray?>()

        val socket = Socket()
        return try {
            socket.connect(InetSocketAddress(host, port), timeoutMs)
            socket.soTimeout = timeoutMs

            val protocol = TlsClientProtocol(socket.getInputStream(), socket.getOutputStream())
            val client = object : DefaultTlsClient(crypto) {
                override fun getSupportedVersions(): Array<ProtocolVersion> = ProtocolVersion.TLSv13.only()

                override fun getSupportedCipherSuites(): IntArray = intArrayOf(
                    CipherSuite.TLS_AES_128_GCM_SHA256,
                    CipherSuite.TLS_AES_256_GCM_SHA384,
                    CipherSuite.TLS_CHACHA20_POLY1305_SHA256,
                )

                override fun notifyHandshakeComplete() {
                    super.notifyHandshakeComplete()
                    exportedRef.set(context.exportKeyingMaterial(EXPORT_LABEL, null, EXPORT_LEN))
                }

                override fun getAuthentication(): TlsAuthentication = object : AbstractTlsAuthentication() {
                    override fun notifyServerCertificate(serverCertificate: TlsServerCertificate?) = Unit

                    override fun getClientCredentials(certificateRequest: CertificateRequest?): TlsCredentials? {
                        if (certificateRequest == null) return null
                        val tlsCert = BcTlsCertificate(crypto, certHolder.encoded)
                        val ctxBytes = certificateRequest.certificateRequestContext ?: TlsUtils.EMPTY_BYTES
                        val chain = Certificate(ctxBytes, arrayOf(CertificateEntry(tlsCert, null)))
                        val sigAlg = chooseRsaPssAlg(certificateRequest)
                        return BcDefaultTlsCredentialedSigner(
                            TlsCryptoParameters(context), crypto, privParam, chain, sigAlg,
                        )
                    }
                }
            }

            protocol.connect(client)
            val exported = exportedRef.get()
                ?: return PairResult(false, message = "TLS handshake completed without exporter material.")

            val password = code.toByteArray(Charsets.UTF_8) + exported
            val spake = AdbSpake2(isAlice = true, myName = CLIENT_NAME, theirName = SERVER_NAME, password = password)
            val mySpakeMsg = spake.generateMessage()

            val tlsIn = DataInputStream(protocol.inputStream)
            val tlsOut = protocol.outputStream

            writePacket(tlsOut, PACKET_SPAKE2_MSG, mySpakeMsg)
            val (peerType, peerSpakeMsg) = readPacket(tlsIn)
            if (peerType != PACKET_SPAKE2_MSG) {
                return PairResult(false, message = "Unexpected pairing packet type $peerType during SPAKE2.")
            }

            val spakeSecret = spake.processMessage(peerSpakeMsg)
            val aesKey = hkdfSha256(spakeSecret, HKDF_INFO, 16)

            val plainPeerInfo = ByteArray(PEER_INFO_SIZE)
            plainPeerInfo[0] = PEER_INFO_ADB_RSA_PUB_KEY
            val pubBytes = keys.publicKeyWireBytes()
            val copyLen = minOf(pubBytes.size, PEER_INFO_SIZE - 1)
            System.arraycopy(pubBytes, 0, plainPeerInfo, 1, copyLen)

            val encryptedMine = gcmEncrypt(aesKey, seq = 0L, plainPeerInfo)
            writePacket(tlsOut, PACKET_PEER_INFO, encryptedMine)

            val (infoType, encryptedTheirs) = readPacket(tlsIn)
            if (infoType != PACKET_PEER_INFO) {
                return PairResult(false, message = "Unexpected pairing packet type $infoType during PeerInfo.")
            }
            val decrypted = runCatching { gcmDecrypt(aesKey, seq = 0L, encryptedTheirs) }
                .getOrElse {
                    return PairResult(false, message = "Pairing code mismatch or rejected by device.")
                }

            val guid = if (decrypted.size > 1) {
                val end = decrypted.indexOf(0, startIndex = 1).let { if (it < 0) decrypted.size else it }
                String(decrypted, 1, end - 1, Charsets.UTF_8).trim().ifEmpty { null }
            } else {
                null
            }
            runCatching { protocol.close() }
            PairResult(true, peerGuid = guid, message = "Paired successfully with $host:$port.")
        } catch (e: Exception) {
            PairResult(false, message = e.message ?: "Pairing failed against $host:$port.")
        } finally {
            runCatching { socket.close() }
        }
    }

    private fun chooseRsaPssAlg(req: CertificateRequest): SignatureAndHashAlgorithm {
        val supported = req.supportedSignatureAlgorithms
        if (supported != null) {
            for (alg in supported) {
                if (alg is SignatureAndHashAlgorithm && alg == SignatureAndHashAlgorithm.rsa_pss_rsae_sha256) {
                    return alg
                }
            }
        }
        return SignatureAndHashAlgorithm.rsa_pss_rsae_sha256
    }

    private fun writePacket(out: OutputStream, type: Byte, payload: ByteArray) {
        val header = ByteBuffer.allocate(6).order(ByteOrder.BIG_ENDIAN).apply {
            put(PROTOCOL_VERSION)
            put(type)
            putInt(payload.size)
        }.array()
        out.write(header)
        out.write(payload)
        out.flush()
    }

    private fun readPacket(input: DataInputStream): Pair<Byte, ByteArray> {
        val header = ByteArray(6)
        input.readFully(header)
        val buf = ByteBuffer.wrap(header).order(ByteOrder.BIG_ENDIAN)
        val version = buf.get()
        val type = buf.get()
        val size = buf.getInt()
        if (version != PROTOCOL_VERSION) throw EOFException("Unsupported pairing version $version")
        if (size < 0 || size > MAX_PAYLOAD_SIZE) throw EOFException("Invalid pairing payload size $size")
        val payload = ByteArray(size)
        input.readFully(payload)
        return type to payload
    }

    /** RFC 5869 HKDF-SHA256 with empty salt for AES-128-GCM key derivation. */
    internal fun hkdfSha256(ikm: ByteArray, info: ByteArray, length: Int): ByteArray {
        val extractMac = Mac.getInstance("HmacSHA256")
        extractMac.init(SecretKeySpec(ByteArray(32), "HmacSHA256"))
        val prk = extractMac.doFinal(ikm)

        val expandMac = Mac.getInstance("HmacSHA256")
        expandMac.init(SecretKeySpec(prk, "HmacSHA256"))
        val result = ByteArray(length)
        var t = ByteArray(0)
        var offset = 0
        var counter: Byte = 1
        while (offset < length) {
            expandMac.reset()
            expandMac.update(t)
            expandMac.update(info)
            expandMac.update(counter)
            t = expandMac.doFinal()
            val copy = minOf(t.size, length - offset)
            System.arraycopy(t, 0, result, offset, copy)
            offset += copy
            counter = (counter + 1).toByte()
        }
        return result
    }

    internal fun gcmEncrypt(key: ByteArray, seq: Long, plaintext: ByteArray): ByteArray {
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, SecretKeySpec(key, "AES"), GCMParameterSpec(128, sequenceNonce(seq)))
        return cipher.doFinal(plaintext)
    }

    internal fun gcmDecrypt(key: ByteArray, seq: Long, ciphertext: ByteArray): ByteArray {
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.DECRYPT_MODE, SecretKeySpec(key, "AES"), GCMParameterSpec(128, sequenceNonce(seq)))
        return cipher.doFinal(ciphertext)
    }

    private fun sequenceNonce(seq: Long): ByteArray = ByteBuffer.allocate(12).order(ByteOrder.LITTLE_ENDIAN).apply {
        putLong(seq)
        putInt(0)
    }.array()

    private fun ByteArray.indexOf(value: Byte, startIndex: Int): Int {
        for (i in startIndex until size) if (this[i] == value) return i
        return -1
    }
}
