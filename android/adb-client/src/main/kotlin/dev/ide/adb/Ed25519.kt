package dev.ide.adb

import java.math.BigInteger

/**
 * Just enough edwards25519 for SPAKE2: point addition, negation, scalar multiplication by an arbitrary
 * (unreduced) integer, and the standard 32-byte encoding. A straight port of the RFC 8032 §6 reference code on
 * [BigInteger]: slow and not constant-time, which is fine for the one key exchange a pairing does.
 *
 * Scalars are never reduced modulo the group order here. SPAKE2's M and N points are not in the prime-order
 * subgroup, and BoringSSL relies on the exact integer (a multiple of eight) to cancel their small-order part.
 */
internal object Ed25519 {
    val P: BigInteger = BigInteger.ONE.shiftLeft(255) - BigInteger.valueOf(19)

    /** Order of the prime-order subgroup. */
    val L: BigInteger = BigInteger.ONE.shiftLeft(252) + BigInteger("27742317777372353535851937790883648493")

    private val TWO = BigInteger.valueOf(2)
    private val D: BigInteger = BigInteger.valueOf(-121665).mod(P) * BigInteger.valueOf(121666).modInverse(P) % P
    private val SQRT_M1: BigInteger = TWO.modPow((P - BigInteger.ONE).shiftRight(2), P)

    /** A point in extended coordinates (X:Y:Z:T), x = X/Z, y = Y/Z, x·y = T/Z. */
    class Point(val x: BigInteger, val y: BigInteger, val z: BigInteger, val t: BigInteger)

    val IDENTITY = Point(BigInteger.ZERO, BigInteger.ONE, BigInteger.ONE, BigInteger.ZERO)

    val BASE: Point = run {
        val y = BigInteger.valueOf(4) * BigInteger.valueOf(5).modInverse(P) % P
        val x = recoverX(y, 0) ?: error("base point")
        Point(x, y, BigInteger.ONE, x * y % P)
    }

    fun add(a: Point, b: Point): Point {
        val aa = (a.y - a.x) * (b.y - b.x) % P
        val bb = (a.y + a.x) * (b.y + b.x) % P
        val c = TWO * a.t * b.t % P * D % P
        val d = TWO * a.z * b.z % P
        val e = bb - aa
        val f = d - c
        val g = d + c
        val h = bb + aa
        return Point((e * f).mod(P), (g * h).mod(P), (f * g).mod(P), (e * h).mod(P))
    }

    fun negate(a: Point): Point = Point(a.x.negate().mod(P), a.y, a.z, a.t.negate().mod(P))

    fun subtract(a: Point, b: Point): Point = add(a, negate(b))

    /** [k]·[p] for any non-negative [k], by double-and-add from the top bit. */
    fun multiply(p: Point, k: BigInteger): Point {
        require(k.signum() >= 0) { "negative scalar" }
        var r = IDENTITY
        for (i in k.bitLength() - 1 downTo 0) {
            r = add(r, r)
            if (k.testBit(i)) r = add(r, p)
        }
        return r
    }

    fun encode(p: Point): ByteArray {
        val zInv = p.z.modInverse(P)
        val x = p.x * zInv % P
        val y = p.y * zInv % P
        val out = toLittleEndian(y, 32)
        if (x.testBit(0)) out[31] = (out[31].toInt() or 0x80).toByte()
        return out
    }

    /** The point [bytes] encodes, or null when it is not on the curve. */
    fun decode(bytes: ByteArray): Point? {
        if (bytes.size != 32) return null
        val raw = fromLittleEndian(bytes)
        val sign = if (raw.testBit(255)) 1 else 0
        val y = raw.clearBit(255)
        val x = recoverX(y, sign) ?: return null
        return Point(x, y, BigInteger.ONE, x * y % P)
    }

    fun affine(p: Point): Pair<BigInteger, BigInteger> {
        val zInv = p.z.modInverse(P)
        return (p.x * zInv % P) to (p.y * zInv % P)
    }

    private fun recoverX(y: BigInteger, sign: Int): BigInteger? {
        if (y >= P) return null
        val x2 = (y * y - BigInteger.ONE) * (D * y * y + BigInteger.ONE).modInverse(P) % P
        val x2m = x2.mod(P)
        if (x2m.signum() == 0) return if (sign == 1) null else BigInteger.ZERO
        var x = x2m.modPow((P + BigInteger.valueOf(3)).shiftRight(3), P)
        if ((x * x - x2m).mod(P).signum() != 0) x = x * SQRT_M1 % P
        if ((x * x - x2m).mod(P).signum() != 0) return null
        if ((if (x.testBit(0)) 1 else 0) != sign) x = P - x
        return x
    }

    fun fromLittleEndian(bytes: ByteArray): BigInteger {
        val be = bytes.reversedArray()
        return BigInteger(1, be)
    }

    fun toLittleEndian(v: BigInteger, size: Int): ByteArray {
        val be = v.toByteArray()
        val out = ByteArray(size)
        // toByteArray may carry a leading sign byte; copy the low [size] bytes, reversed.
        for (i in 0 until minOf(size, be.size)) out[i] = be[be.size - 1 - i]
        return out
    }
}
