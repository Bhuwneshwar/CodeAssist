package dev.ide.core.adb

import java.math.BigInteger
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.security.MessageDigest
import java.security.SecureRandom

/**
 * Pure-Kotlin BoringSSL-compatible SPAKE2 over Edwards25519 (`spake25519`), used by Android 11+
 * Wireless Debugging pairing (`_adb-tls-pairing._tcp`).
 */
internal class AdbSpake2(
    private val isAlice: Boolean,
    private val myName: ByteArray,
    private val theirName: ByteArray,
    password: ByteArray,
    private val random: SecureRandom = SecureRandom(),
) {
    private val passwordScalar: BigInteger
    private val privateKey: BigInteger
    private var myMsg: ByteArray? = null

    init {
        val hash = MessageDigest.getInstance("SHA-512").digest(password)
        passwordScalar = decodeLittleEndianUnsigned(hash).mod(L)
        val xBytes = ByteArray(64)
        random.nextBytes(xBytes)
        val xModL = decodeLittleEndianUnsigned(xBytes).mod(L)
        // Multiply by cofactor 8 (left_shift_3) so subgroup torsion cancels during processMessage.
        privateKey = xModL.shiftLeft(3)
    }

    /** Generates this party's 32-byte blinded Ed25519 point: `privateKey * B + w * (M or N)`. */
    fun generateMessage(): ByteArray {
        val blindPoint = if (isAlice) POINT_M else POINT_N
        val res = scalarMult(BASE_POINT, privateKey).add(scalarMult(blindPoint, passwordScalar))
        return encodePoint(res).also { myMsg = it }
    }

    /** Processes [theirMsg] and returns the 64-byte BoringSSL transcript digest (`SHA-512`). */
    fun processMessage(theirMsg: ByteArray): ByteArray {
        require(theirMsg.size == 32) { "Expected 32-byte SPAKE2 message, got ${theirMsg.size}" }
        val mine = myMsg ?: generateMessage()
        val peerPoint = decodePoint(theirMsg)
        val unblindBase = if (isAlice) POINT_N else POINT_M
        val dhInput = peerPoint.add(scalarMult(unblindBase, passwordScalar).negate())
        val shared = encodePoint(scalarMult(dhInput, privateKey))

        val (aliceName, bobName, aliceMsg, bobMsg) = if (isAlice) {
            TranscriptParts(myName, theirName, mine, theirMsg)
        } else {
            TranscriptParts(theirName, myName, theirMsg, mine)
        }
        val pwScalarBytes = encodeLittleEndian32(passwordScalar)
        val md = MessageDigest.getInstance("SHA-512")
        updateWithLengthPrefix(md, aliceName)
        updateWithLengthPrefix(md, bobName)
        updateWithLengthPrefix(md, aliceMsg)
        updateWithLengthPrefix(md, bobMsg)
        updateWithLengthPrefix(md, shared)
        updateWithLengthPrefix(md, pwScalarBytes)
        return md.digest()
    }

    private data class TranscriptParts(
        val aliceName: ByteArray,
        val bobName: ByteArray,
        val aliceMsg: ByteArray,
        val bobMsg: ByteArray,
    )

    /** Extended Twisted Edwards point `(X, Y, Z, T)` with `a = -1 mod p`. */
    internal class ExtPoint(
        val x: BigInteger,
        val y: BigInteger,
        val z: BigInteger,
        val t: BigInteger,
    ) {
        fun add(other: ExtPoint): ExtPoint {
            val a = y.subtract(x).mod(P).multiply(other.y.subtract(other.x).mod(P)).mod(P)
            val b = y.add(x).mod(P).multiply(other.y.add(other.x).mod(P)).mod(P)
            val c = t.multiply(TWO_D).mod(P).multiply(other.t).mod(P)
            val d = z.multiply(TWO).multiply(other.z).mod(P)
            val e = b.subtract(a).mod(P)
            val f = d.subtract(c).mod(P)
            val g = d.add(c).mod(P)
            val h = b.add(a).mod(P)
            return ExtPoint(
                e.multiply(f).mod(P),
                g.multiply(h).mod(P),
                f.multiply(g).mod(P),
                e.multiply(h).mod(P),
            )
        }

        fun negate(): ExtPoint = ExtPoint(P.subtract(x).mod(P), y, z, P.subtract(t).mod(P))

        fun toAffine(): Pair<BigInteger, BigInteger> {
            val zInv = z.modInverse(P)
            return x.multiply(zInv).mod(P) to y.multiply(zInv).mod(P)
        }
    }

    companion object {
        // Edwards25519 prime field p = 2^255 - 19 and subgroup order L = 2^252 + 27742317777372353535851937790883648493.
        val P: BigInteger = BigInteger.ONE.shiftLeft(255).subtract(BigInteger.valueOf(19))
        val L: BigInteger = BigInteger.ONE.shiftLeft(252)
            .add(BigInteger("27742317777372353535851937790883648493"))
        private val TWO = BigInteger.valueOf(2)
        private val D: BigInteger = BigInteger.valueOf(-121665).mod(P)
            .multiply(BigInteger.valueOf(121666).modInverse(P)).mod(P)
        private val TWO_D: BigInteger = D.multiply(TWO).mod(P)
        private val SQRT_M1: BigInteger = TWO.modPow(P.subtract(BigInteger.ONE).shiftRight(2), P)
        private val EXP_P_MINUS_5_OVER_8: BigInteger = P.subtract(BigInteger.valueOf(5)).shiftRight(3)

        private val IDENTITY = ExtPoint(BigInteger.ZERO, BigInteger.ONE, BigInteger.ONE, BigInteger.ZERO)

        // Base point y = 4 / 5 mod p, even x.
        val BASE_POINT: ExtPoint by lazy {
            val bytes = ByteArray(32)
            val y = BigInteger.valueOf(4).multiply(BigInteger.valueOf(5).modInverse(P)).mod(P)
            val yBytes = encodeLittleEndian32(y)
            System.arraycopy(yBytes, 0, bytes, 0, 32)
            // RFC 8032 standard base point x is even, so top sign bit stays 0.
            decodePoint(bytes)
        }

        // BoringSSL spake25519.c compressed M & N encodings.
        private val M_BYTES = hexToBytes("5ada7e4bf6ddd9adb6626d32131c6b5c51a1e347a3478f53cfcf441b88eed12e")
        private val N_BYTES = hexToBytes("10e3df0ae37d8e7a99b5fe74b44672103dbddcbd06af680d71329a11693bc778")

        internal val POINT_M: ExtPoint by lazy { decodePoint(M_BYTES) }
        internal val POINT_N: ExtPoint by lazy { decodePoint(N_BYTES) }

        fun scalarMult(point: ExtPoint, scalar: BigInteger): ExtPoint {
            var acc = IDENTITY
            var cur = point
            val bits = scalar.bitLength()
            for (i in 0 until bits) {
                if (scalar.testBit(i)) acc = acc.add(cur)
                cur = cur.add(cur)
            }
            return acc
        }

        fun encodePoint(point: ExtPoint): ByteArray {
            val (x, y) = point.toAffine()
            val out = encodeLittleEndian32(y)
            if (x.testBit(0)) out[31] = (out[31].toInt() or 0x80).toByte()
            return out
        }

        fun decodePoint(encoded: ByteArray): ExtPoint {
            require(encoded.size == 32) { "Expected 32 bytes for Ed25519 point" }
            val copy = encoded.copyOf()
            val sign = (copy[31].toInt() ushr 7) and 1
            copy[31] = (copy[31].toInt() and 0x7F).toByte()
            val y = decodeLittleEndianUnsigned(copy)
            require(y < P) { "Invalid Ed25519 y-coordinate" }

            val y2 = y.multiply(y).mod(P)
            val u = y2.subtract(BigInteger.ONE).mod(P)
            val v = D.multiply(y2).add(BigInteger.ONE).mod(P)
            val v3 = v.modPow(BigInteger.valueOf(3), P)
            val v7 = v3.multiply(v3).mod(P).multiply(v).mod(P)
            var x = u.multiply(v3).mod(P)
                .multiply(u.multiply(v7).mod(P).modPow(EXP_P_MINUS_5_OVER_8, P))
                .mod(P)

            val check = v.multiply(x).mod(P).multiply(x).mod(P)
            if (check != u) {
                require(check == P.subtract(u).mod(P)) { "Point does not lie on Ed25519 curve" }
                x = x.multiply(SQRT_M1).mod(P)
                require(v.multiply(x).mod(P).multiply(x).mod(P) == u) { "Invalid Ed25519 root" }
            }
            if (x == BigInteger.ZERO && sign == 1) throw IllegalArgumentException("Non-canonical zero point")
            if ((if (x.testBit(0)) 1 else 0) != sign) x = P.subtract(x)
            val t = x.multiply(y).mod(P)
            return ExtPoint(x, y, BigInteger.ONE, t)
        }

        private fun updateWithLengthPrefix(md: MessageDigest, data: ByteArray) {
            val lenBuf = ByteBuffer.allocate(8).order(ByteOrder.LITTLE_ENDIAN).putLong(data.size.toLong()).array()
            md.update(lenBuf)
            md.update(data)
        }

        internal fun decodeLittleEndianUnsigned(bytes: ByteArray): BigInteger {
            val be = ByteArray(bytes.size)
            for (i in bytes.indices) be[i] = bytes[bytes.size - 1 - i]
            return BigInteger(1, be)
        }

        internal fun encodeLittleEndian32(value: BigInteger): ByteArray {
            val be = value.toByteArray()
            val out = ByteArray(32)
            for (i in 0 until minOf(32, be.size)) {
                val b = be[be.size - 1 - i]
                out[i] = b
            }
            return out
        }

        internal fun hexToBytes(hex: String): ByteArray =
            ByteArray(hex.length / 2) { idx -> hex.substring(idx * 2, idx * 2 + 2).toInt(16).toByte() }
    }
}
