package dev.snapmaker.reloaded.touchscreen.updates

import java.math.BigInteger
import java.security.GeneralSecurityException
import java.security.MessageDigest

/** Pure-Kotlin RFC 8032 Ed25519 signature verifier for Android 10 (no platform Ed25519 JCA provider). */
internal class Ed25519Verifier(private val publicKey: ByteArray) {
    private val pointA: Point

    init {
        require(publicKey.size == 32) { "Ed25519 public key must be 32 bytes" }
        pointA = decodePoint(publicKey) ?: throw GeneralSecurityException("Invalid Ed25519 public key")
    }

    fun verify(signature: ByteArray, message: ByteArray) {
        if (signature.size != 64) throw GeneralSecurityException("Invalid signature length")
        val rBytes = signature.copyOfRange(0, 32)
        val sBytes = signature.copyOfRange(32, 64)
        val s = fromLittleEndian(sBytes)
        if (s >= L) throw GeneralSecurityException("Non-canonical S")
        val pointR = decodePoint(rBytes) ?: throw GeneralSecurityException("Invalid R point")
        val digest = MessageDigest.getInstance("SHA-512").apply {
            update(rBytes)
            update(publicKey)
            update(message)
        }.digest()
        val k = fromLittleEndian(digest).mod(L)
        val lhs = scalarMul(BASE, s)
        val rhs = add(pointR, scalarMul(pointA, k))
        if (!equalPoints(lhs, rhs)) throw GeneralSecurityException("Ed25519 verification failed")
    }

    private data class Point(val x: BigInteger, val y: BigInteger, val z: BigInteger, val t: BigInteger)

    companion object {
        private val ZERO = BigInteger.ZERO
        private val ONE = BigInteger.ONE
        private val TWO = BigInteger.valueOf(2)
        private val P = ONE.shiftLeft(255).subtract(BigInteger.valueOf(19))
        private val L = ONE.shiftLeft(252).add(BigInteger("27742317777372353535851937790883648493"))
        private val D = BigInteger.valueOf(-121665).multiply(BigInteger.valueOf(121666).modInverse(P)).mod(P)
        private val TWO_D = D.shiftLeft(1).mod(P)
        private val SQRT_M1 = TWO.modPow(P.subtract(ONE).shiftRight(2), P)
        private val EXP_P_MINUS_5_DIV_8 = P.subtract(BigInteger.valueOf(5)).shiftRight(3)
        private val IDENTITY = Point(ZERO, ONE, ONE, ZERO)
        private val BASE: Point = run {
            val by = BigInteger.valueOf(4).multiply(BigInteger.valueOf(5).modInverse(P)).mod(P)
            val bx = recoverX(by, false)!!
            Point(bx, by, ONE, bx.multiply(by).mod(P))
        }

        private fun fromLittleEndian(bytes: ByteArray): BigInteger =
            BigInteger(1, bytes.reversedArray())

        private fun recoverX(y: BigInteger, sign: Boolean): BigInteger? {
            if (y >= P) return null
            val y2 = y.multiply(y).mod(P)
            val u = y2.subtract(ONE).mod(P)
            val v = D.multiply(y2).add(ONE).mod(P)
            val v3 = v.multiply(v).mod(P).multiply(v).mod(P)
            val v7 = v3.multiply(v3).mod(P).multiply(v).mod(P)
            var x = u.multiply(v3).mod(P).multiply(u.multiply(v7).mod(P).modPow(EXP_P_MINUS_5_DIV_8, P)).mod(P)
            val vx2 = v.multiply(x).mod(P).multiply(x).mod(P)
            if (vx2 != u) {
                if (vx2 != u.negate().mod(P)) return null
                x = x.multiply(SQRT_M1).mod(P)
            }
            if (x == ZERO && sign) return null
            if (x.testBit(0) != sign) x = P.subtract(x)
            return x
        }

        private fun decodePoint(encoded: ByteArray): Point? {
            val copy = encoded.copyOf()
            val sign = (copy[31].toInt() and 0x80) != 0
            copy[31] = (copy[31].toInt() and 0x7F).toByte()
            val y = fromLittleEndian(copy)
            val x = recoverX(y, sign) ?: return null
            return Point(x, y, ONE, x.multiply(y).mod(P))
        }

        private fun add(p1: Point, p2: Point): Point {
            val a = p1.y.subtract(p1.x).multiply(p2.y.subtract(p2.x)).mod(P)
            val b = p1.y.add(p1.x).multiply(p2.y.add(p2.x)).mod(P)
            val c = TWO_D.multiply(p1.t).mod(P).multiply(p2.t).mod(P)
            val d = TWO.multiply(p1.z).mod(P).multiply(p2.z).mod(P)
            val e = b.subtract(a).mod(P)
            val f = d.subtract(c).mod(P)
            val g = d.add(c).mod(P)
            val h = b.add(a).mod(P)
            return Point(e.multiply(f).mod(P), g.multiply(h).mod(P), f.multiply(g).mod(P), e.multiply(h).mod(P))
        }

        private fun scalarMul(base: Point, scalar: BigInteger): Point {
            var q = IDENTITY
            var p = base
            for (i in 0 until scalar.bitLength()) {
                if (scalar.testBit(i)) q = add(q, p)
                p = add(p, p)
            }
            return q
        }

        private fun equalPoints(p1: Point, p2: Point): Boolean =
            p1.x.multiply(p2.z).subtract(p2.x.multiply(p1.z)).mod(P) == ZERO &&
                p1.y.multiply(p2.z).subtract(p2.y.multiply(p1.z)).mod(P) == ZERO
    }
}
