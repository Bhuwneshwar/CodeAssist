package dev.ide.core.adb

import org.bouncycastle.asn1.x500.X500Name
import org.bouncycastle.cert.jcajce.JcaX509CertificateConverter
import org.bouncycastle.cert.jcajce.JcaX509v3CertificateBuilder
import org.bouncycastle.jce.provider.BouncyCastleProvider
import org.bouncycastle.operator.jcajce.JcaContentSignerBuilder
import java.math.BigInteger
import java.net.Socket
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.file.Files
import java.nio.file.Path
import java.security.KeyFactory
import java.security.KeyPair
import java.security.KeyPairGenerator
import java.security.Principal
import java.security.PrivateKey
import java.security.Provider
import java.security.SecureRandom
import java.security.Security
import java.security.cert.X509Certificate
import java.security.interfaces.RSAPrivateCrtKey
import java.security.interfaces.RSAPublicKey
import java.security.spec.PKCS8EncodedKeySpec
import java.security.spec.RSAPublicKeySpec
import java.util.Base64
import java.util.Date
import javax.crypto.Cipher
import javax.net.ssl.KeyManager
import javax.net.ssl.SSLContext
import javax.net.ssl.TrustManager
import javax.net.ssl.X509ExtendedKeyManager
import javax.net.ssl.X509TrustManager

/**
 * Persistent 2048-bit RSA identity for the built-in Wireless ADB client.
 *
 * Generates and stores a PKCS#8 keypair ([adbkey.pk8]) and its Android `RSAPublicKey`-encoded public key
 * ([adbkey.pub]) under [adbDir], along with an on-demand self-signed X.509 certificate for TLS connect/pairing
 * and PKCS#1 v1.5 token signing for legacy TCP `AUTH`.
 */
class AdbKeyManager(private val adbDir: Path) {
    val keyPair: KeyPair by lazy { loadOrCreateKeyPair() }
    val certificate: X509Certificate by lazy { createSelfSignedCert(keyPair) }

    /** Android-encoded `RSAPublicKey` line without trailing NUL (Base64 + `" rebyb@codeassist"`). */
    fun publicKeyString(): String = encodeAdbPublicKey(keyPair.public as RSAPublicKey, "rebyb@codeassist")

    /** Same payload terminated by NUL, matching what `AUTH(RSAPUBLICKEY)` and `PeerInfo` carry on the wire. */
    fun publicKeyWireBytes(): ByteArray = (publicKeyString() + "\u0000").toByteArray(Charsets.UTF_8)

    /** Signs a 20-byte ADB `AUTH(TOKEN)` challenge using raw SHA-1 DigestInfo + PKCS#1 v1.5 padding. */
    fun signToken(token: ByteArray): ByteArray {
        val digestInfo = ByteArray(SHA1_DIGEST_INFO_PREFIX.size + token.size)
        System.arraycopy(SHA1_DIGEST_INFO_PREFIX, 0, digestInfo, 0, SHA1_DIGEST_INFO_PREFIX.size)
        System.arraycopy(token, 0, digestInfo, SHA1_DIGEST_INFO_PREFIX.size, token.size)
        val cipher = Cipher.getInstance("RSA/ECB/PKCS1Padding")
        cipher.init(Cipher.ENCRYPT_MODE, keyPair.private)
        return cipher.doFinal(digestInfo)
    }

    /** Client TLS context presenting [certificate] (if requested by `adbd`) and trusting peer ephemeral certs. */
    fun createTlsContext(): SSLContext {
        val cert = certificate
        val key = keyPair.private
        val km = object : X509ExtendedKeyManager() {
            override fun getClientAliases(keyType: String?, issuers: Array<out Principal>?): Array<String> =
                if (keyType == "RSA") arrayOf(ALIAS) else emptyArray()

            override fun chooseClientAlias(
                keyType: Array<out String>?,
                issuers: Array<out Principal>?,
                socket: Socket?,
            ): String? = if (keyType?.any { it.equals("RSA", ignoreCase = true) } != false) ALIAS else null

            override fun getServerAliases(keyType: String?, issuers: Array<out Principal>?): Array<String> = emptyArray()
            override fun chooseServerAlias(keyType: String?, issuers: Array<out Principal>?, socket: Socket?): String? = null
            override fun getCertificateChain(alias: String?): Array<X509Certificate>? =
                if (alias == ALIAS) arrayOf(cert) else null

            override fun getPrivateKey(alias: String?): PrivateKey? =
                if (alias == ALIAS) key else null
        }
        val tm = object : X509TrustManager {
            override fun checkClientTrusted(chain: Array<out X509Certificate>?, authType: String?) = Unit
            override fun checkServerTrusted(chain: Array<out X509Certificate>?, authType: String?) = Unit
            override fun getAcceptedIssuers(): Array<X509Certificate> = emptyArray()
        }
        return SSLContext.getInstance("TLS").apply {
            init(arrayOf<KeyManager>(km), arrayOf<TrustManager>(tm), SecureRandom())
        }
    }

    @Synchronized
    private fun loadOrCreateKeyPair(): KeyPair {
        val privFile = adbDir.resolve("adbkey.pk8")
        val pubFile = adbDir.resolve("adbkey.pub")
        if (Files.isRegularFile(privFile)) {
            runCatching {
                val der = Files.readAllBytes(privFile)
                val kf = KeyFactory.getInstance("RSA")
                val priv = kf.generatePrivate(PKCS8EncodedKeySpec(der)) as RSAPrivateCrtKey
                val pub = kf.generatePublic(RSAPublicKeySpec(priv.modulus, priv.publicExponent))
                if (!Files.isRegularFile(pubFile)) {
                    Files.write(pubFile, (encodeAdbPublicKey(pub as RSAPublicKey, "rebyb@codeassist") + "\n").toByteArray(Charsets.UTF_8))
                }
                return KeyPair(pub, priv)
            }
        }
        Files.createDirectories(adbDir)
        val kp = KeyPairGenerator.getInstance("RSA").apply { initialize(KEY_BITS, SecureRandom()) }.generateKeyPair()
        Files.write(privFile, kp.private.encoded)
        Files.write(pubFile, (encodeAdbPublicKey(kp.public as RSAPublicKey, "rebyb@codeassist") + "\n").toByteArray(Charsets.UTF_8))
        return kp
    }

    companion object {
        private const val ALIAS = "adb"
        private const val KEY_BITS = 2048
        private const val RSA_NUM_WORDS = 64

        private val SHA1_DIGEST_INFO_PREFIX = byteArrayOf(
            0x30, 0x21, 0x30, 0x09, 0x06, 0x05, 0x2b, 0x0e,
            0x03, 0x02, 0x1a, 0x05, 0x00, 0x04, 0x14,
        )

        /** Encodes [pub] in AOSP's 524-byte `RSAPublicKey` struct + Base64 + label. */
        fun encodeAdbPublicKey(pub: RSAPublicKey, label: String): String {
            val n = pub.modulus
            val r32 = BigInteger.ONE.shiftLeft(32)
            val n0inv = r32.subtract(n.mod(r32).modInverse(r32))
            val r2 = BigInteger.ONE.shiftLeft(KEY_BITS * 2).mod(n)

            val buf = ByteBuffer.allocate(4 + 4 + RSA_NUM_WORDS * 4 * 2 + 4).order(ByteOrder.LITTLE_ENDIAN)
            buf.putInt(RSA_NUM_WORDS)
            buf.putInt(n0inv.toInt())
            writeWordsLe(buf, n)
            writeWordsLe(buf, r2)
            buf.putInt(pub.publicExponent.toInt())
            val b64 = Base64.getEncoder().encodeToString(buf.array())
            return "$b64 $label"
        }

        private fun writeWordsLe(buf: ByteBuffer, value: BigInteger) {
            val mask32 = BigInteger.valueOf(0xFFFFFFFFL)
            var v = value
            repeat(RSA_NUM_WORDS) {
                buf.putInt(v.and(mask32).toInt())
                v = v.shiftRight(32)
            }
        }

        private fun bouncyCastle(): Provider =
            Security.getProvider(BouncyCastleProvider.PROVIDER_NAME)
                ?: BouncyCastleProvider().also { Security.addProvider(it) }

        private fun createSelfSignedCert(kp: KeyPair): X509Certificate {
            val bc = bouncyCastle()
            val now = System.currentTimeMillis()
            val notBefore = Date(now - 24L * 60 * 60 * 1000)
            val notAfter = Date(now + 10L * 365 * 24 * 60 * 60 * 1000)
            val subject = X500Name("CN=RebyB Code Assist ADB")
            val serial = BigInteger(64, SecureRandom()).abs().max(BigInteger.ONE)
            val builder = JcaX509v3CertificateBuilder(subject, serial, notBefore, notAfter, subject, kp.public)
            val signer = JcaContentSignerBuilder("SHA256withRSA").setProvider(bc).build(kp.private)
            return JcaX509CertificateConverter().setProvider(bc).getCertificate(builder.build(signer))
        }
    }
}
