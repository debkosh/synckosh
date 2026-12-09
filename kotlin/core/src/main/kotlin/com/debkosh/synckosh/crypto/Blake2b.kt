package com.debkosh.synckosh.crypto

/**
 * Blake2b is RFC 7693's BLAKE2b, unkeyed, with an output of 1 to 64 bytes. Argon2id hashes with
 * it; the JDK and Android have no BLAKE2b.
 */
internal class Blake2b(private val outLen: Int) {
    private val h = IV.copyOf()
    private val buf = ByteArray(128)
    private var bufLen = 0
    private var counter = 0L
    private val v = LongArray(16)
    private val m = LongArray(16)

    init {
        require(outLen in 1..64) { "BLAKE2b output: $outLen bytes, want 1 to 64" }
        h[0] = h[0] xor (0x01010000L or outLen.toLong())
    }

    internal fun update(data: ByteArray, off: Int = 0, len: Int = data.size - off): Blake2b {
        var o = off
        val end = off + len
        while (o < end) {
            // The last block is compressed in digest, with the final flag, so a full buffer
            // waits until more data comes.
            if (bufLen == 128) {
                counter += 128
                compress(buf, 0, false)
                bufLen = 0
            }
            val n = minOf(128 - bufLen, end - o)
            data.copyInto(buf, bufLen, o, o + n)
            bufLen += n
            o += n
        }
        return this
    }

    /** updateInt feeds v as 4 little-endian bytes, as Argon2 writes its lengths. */
    internal fun updateInt(v: Int): Blake2b {
        val b = ByteArray(4)
        for (i in 0 until 4) b[i] = (v ushr (8 * i)).toByte()
        return update(b)
    }

    /** digest writes the hash into out at off. The hasher is spent after. */
    internal fun digest(out: ByteArray = ByteArray(outLen), off: Int = 0): ByteArray {
        counter += bufLen
        buf.fill(0, bufLen)
        compress(buf, 0, true)
        for (i in 0 until outLen) out[off + i] = (h[i ushr 3] ushr (8 * (i and 7))).toByte()
        return out
    }

    private fun compress(block: ByteArray, off: Int, last: Boolean) {
        for (i in 0 until 16) m[i] = longLE(block, off + 8 * i)
        h.copyInto(v)
        IV.copyInto(v, 8)
        v[12] = v[12] xor counter
        if (last) v[14] = v[14].inv()
        for (r in 0 until 12) {
            val s = SIGMA[r % 10]
            g(0, 4, 8, 12, m[s[0]], m[s[1]])
            g(1, 5, 9, 13, m[s[2]], m[s[3]])
            g(2, 6, 10, 14, m[s[4]], m[s[5]])
            g(3, 7, 11, 15, m[s[6]], m[s[7]])
            g(0, 5, 10, 15, m[s[8]], m[s[9]])
            g(1, 6, 11, 12, m[s[10]], m[s[11]])
            g(2, 7, 8, 13, m[s[12]], m[s[13]])
            g(3, 4, 9, 14, m[s[14]], m[s[15]])
        }
        for (i in 0 until 8) h[i] = h[i] xor v[i] xor v[i + 8]
    }

    private fun g(a: Int, b: Int, c: Int, d: Int, x: Long, y: Long) {
        v[a] += v[b] + x; v[d] = java.lang.Long.rotateRight(v[d] xor v[a], 32)
        v[c] += v[d]; v[b] = java.lang.Long.rotateRight(v[b] xor v[c], 24)
        v[a] += v[b] + y; v[d] = java.lang.Long.rotateRight(v[d] xor v[a], 16)
        v[c] += v[d]; v[b] = java.lang.Long.rotateRight(v[b] xor v[c], 63)
    }

    internal companion object {
        private val IV = longArrayOf(
            0x6a09e667f3bcc908UL.toLong(), 0xbb67ae8584caa73bUL.toLong(),
            0x3c6ef372fe94f82bUL.toLong(), 0xa54ff53a5f1d36f1UL.toLong(),
            0x510e527fade682d1UL.toLong(), 0x9b05688c2b3e6c1fUL.toLong(),
            0x1f83d9abfb41bd6bUL.toLong(), 0x5be0cd19137e2179UL.toLong(),
        )

        private val SIGMA = arrayOf(
            intArrayOf(0, 1, 2, 3, 4, 5, 6, 7, 8, 9, 10, 11, 12, 13, 14, 15),
            intArrayOf(14, 10, 4, 8, 9, 15, 13, 6, 1, 12, 0, 2, 11, 7, 5, 3),
            intArrayOf(11, 8, 12, 0, 5, 2, 15, 13, 10, 14, 3, 6, 7, 1, 9, 4),
            intArrayOf(7, 9, 3, 1, 13, 12, 11, 14, 2, 6, 5, 10, 4, 0, 15, 8),
            intArrayOf(9, 0, 5, 7, 2, 4, 10, 15, 14, 1, 11, 12, 6, 8, 3, 13),
            intArrayOf(2, 12, 6, 10, 0, 11, 8, 3, 4, 13, 7, 5, 15, 14, 1, 9),
            intArrayOf(12, 5, 1, 15, 14, 13, 4, 10, 0, 7, 6, 3, 9, 2, 8, 11),
            intArrayOf(13, 11, 7, 14, 12, 1, 3, 9, 5, 0, 15, 4, 8, 6, 2, 10),
            intArrayOf(6, 15, 14, 9, 11, 3, 0, 8, 12, 2, 13, 7, 1, 4, 10, 5),
            intArrayOf(10, 2, 8, 4, 7, 6, 1, 5, 15, 11, 9, 14, 3, 12, 13, 0),
        )

        /** hash is the outLen-byte BLAKE2b of data. */
        internal fun hash(outLen: Int, data: ByteArray): ByteArray = Blake2b(outLen).update(data).digest()
    }
}

internal fun longLE(b: ByteArray, off: Int): Long {
    var r = 0L
    for (i in 7 downTo 0) r = (r shl 8) or (b[off + i].toLong() and 0xff)
    return r
}
