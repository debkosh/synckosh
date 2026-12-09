package com.debkosh.synckosh.crypto

import javax.crypto.AEADBadTagException

/**
 * XChaCha20Poly1305 is the AEAD every box is sealed with, as draft-irtf-cfrg-xchacha-03 builds it
 * on RFC 8439: HChaCha20 turns the key and the nonce's first 16 bytes into a subkey, and
 * ChaCha20-Poly1305 seals with that subkey and the nonce's last 8 bytes. Android ships no
 * XChaCha20, so it is written out here.
 */
internal object XChaCha20Poly1305 {
    internal const val KEY_SIZE: Int = 32
    internal const val NONCE_SIZE: Int = 24
    internal const val TAG_SIZE: Int = 16

    /** seal returns plain encrypted, followed by the 16-byte tag over ad and the ciphertext. */
    internal fun seal(key: ByteArray, nonce: ByteArray, plain: ByteArray, ad: ByteArray): ByteArray {
        val (subkey, n12) = derive(key, nonce)
        val out = ByteArray(plain.size + TAG_SIZE)
        ChaCha20.xor(subkey, n12, 1, plain, plain.size, out)
        tag(subkey, n12, ad, out, plain.size).copyInto(out, plain.size)
        return out
    }

    /**
     * open checks box's tag over ad and the ciphertext and returns the plaintext. It throws
     * AEADBadTagException when the tag doesn't verify, before decrypting anything.
     */
    internal fun open(key: ByteArray, nonce: ByteArray, box: ByteArray, ad: ByteArray): ByteArray {
        val (subkey, n12) = derive(key, nonce)
        if (box.size < TAG_SIZE) throw AEADBadTagException("box shorter than its tag")
        val n = box.size - TAG_SIZE
        val want = tag(subkey, n12, ad, box, n)
        var diff = 0
        for (i in 0 until TAG_SIZE) diff = diff or (want[i].toInt() xor box[n + i].toInt())
        if (diff != 0) throw AEADBadTagException("tag mismatch")
        val out = ByteArray(n)
        ChaCha20.xor(subkey, n12, 1, box, n, out)
        return out
    }

    private fun derive(key: ByteArray, nonce: ByteArray): Pair<ByteArray, ByteArray> {
        require(key.size == KEY_SIZE) { "key: ${key.size} bytes, want $KEY_SIZE" }
        require(nonce.size == NONCE_SIZE) { "nonce: ${nonce.size} bytes, want $NONCE_SIZE" }
        val n12 = ByteArray(12)
        nonce.copyInto(n12, 4, 16, 24)
        return ChaCha20.hChaCha20(key, nonce.copyOfRange(0, 16)) to n12
    }

    /** tag is RFC 8439's Poly1305 over ad, ct, their zero padding and their lengths. */
    private fun tag(key: ByteArray, n12: ByteArray, ad: ByteArray, ct: ByteArray, ctLen: Int): ByteArray {
        val polyKey = ByteArray(64)
        ChaCha20.xor(key, n12, 0, polyKey, 64, polyKey)
        val mac = Poly1305(polyKey)
        mac.padded(ad, ad.size)
        mac.padded(ct, ctLen)
        val lens = ByteArray(16)
        putLongLE(lens, 0, ad.size.toLong())
        putLongLE(lens, 8, ctLen.toLong())
        mac.padded(lens, 16)
        return mac.finish()
    }

    private fun putLongLE(b: ByteArray, off: Int, v: Long) {
        for (i in 0 until 8) b[off + i] = (v ushr (8 * i)).toByte()
    }
}

/** ChaCha20 is RFC 8439's IETF variant (32-bit counter, 96-bit nonce) and HChaCha20. */
internal object ChaCha20 {
    private val SIGMA = intArrayOf(0x61707865, 0x3320646e, 0x79622d32, 0x6b206574)

    /** xor writes len bytes of input XOR the key stream from block counter into out. */
    internal fun xor(key: ByteArray, nonce: ByteArray, counter: Int, input: ByteArray, len: Int, out: ByteArray) {
        val state = IntArray(16)
        SIGMA.copyInto(state)
        for (i in 0 until 8) state[4 + i] = intLE(key, 4 * i)
        state[12] = counter
        for (i in 0 until 3) state[13 + i] = intLE(nonce, 4 * i)
        val x = IntArray(16)
        var off = 0
        while (off < len) {
            state.copyInto(x)
            rounds(x)
            val n = minOf(64, len - off)
            for (i in 0 until n) {
                val w = x[i ushr 2] + state[i ushr 2]
                out[off + i] = (input[off + i].toInt() xor (w ushr (8 * (i and 3)))).toByte()
            }
            off += n
            state[12]++
        }
    }

    /** hChaCha20 derives XChaCha20's subkey from key and a 16-byte nonce. */
    internal fun hChaCha20(key: ByteArray, nonce16: ByteArray): ByteArray {
        val x = IntArray(16)
        SIGMA.copyInto(x)
        for (i in 0 until 8) x[4 + i] = intLE(key, 4 * i)
        for (i in 0 until 4) x[12 + i] = intLE(nonce16, 4 * i)
        rounds(x)
        val out = ByteArray(32)
        for (i in 0 until 4) {
            putIntLE(out, 4 * i, x[i])
            putIntLE(out, 16 + 4 * i, x[12 + i])
        }
        return out
    }

    /** rounds applies ChaCha's 20 rounds to x in place, without adding the input back. */
    private fun rounds(x: IntArray) {
        repeat(10) {
            quarter(x, 0, 4, 8, 12); quarter(x, 1, 5, 9, 13); quarter(x, 2, 6, 10, 14); quarter(x, 3, 7, 11, 15)
            quarter(x, 0, 5, 10, 15); quarter(x, 1, 6, 11, 12); quarter(x, 2, 7, 8, 13); quarter(x, 3, 4, 9, 14)
        }
    }

    private fun quarter(x: IntArray, a: Int, b: Int, c: Int, d: Int) {
        x[a] += x[b]; x[d] = Integer.rotateLeft(x[d] xor x[a], 16)
        x[c] += x[d]; x[b] = Integer.rotateLeft(x[b] xor x[c], 12)
        x[a] += x[b]; x[d] = Integer.rotateLeft(x[d] xor x[a], 8)
        x[c] += x[d]; x[b] = Integer.rotateLeft(x[b] xor x[c], 7)
    }
}

/**
 * Poly1305 is RFC 8439's one-time authenticator, in 26-bit limbs (poly1305-donna). The AEAD
 * feeds it zero-padded 16-byte blocks with padded; update is the general case, for one message.
 */
internal class Poly1305(key: ByteArray) {
    private val r0 = u32(key, 0) and 0x3ffffff
    private val r1 = (u32(key, 3) ushr 2) and 0x3ffff03
    private val r2 = (u32(key, 6) ushr 4) and 0x3ffc0ff
    private val r3 = (u32(key, 9) ushr 6) and 0x3f03fff
    private val r4 = (u32(key, 12) ushr 8) and 0x00fffff
    private val pad = LongArray(4) { u32(key, 16 + 4 * it) }
    private var h0 = 0L
    private var h1 = 0L
    private var h2 = 0L
    private var h3 = 0L
    private var h4 = 0L
    private val block = ByteArray(16)

    /** padded feeds len bytes of data, the last block filled out with zeros to 16 bytes. */
    internal fun padded(data: ByteArray, len: Int) {
        var off = 0
        while (off + 16 <= len) {
            block(data, off)
            off += 16
        }
        if (off < len) {
            block.fill(0)
            data.copyInto(block, 0, off, len)
            block(block, 0)
        }
    }

    /** update feeds a whole message: a short last block ends in a 1 byte instead of the 2^128 bit. */
    internal fun update(data: ByteArray) {
        var off = 0
        while (off + 16 <= data.size) {
            block(data, off)
            off += 16
        }
        if (off < data.size) {
            block.fill(0)
            data.copyInto(block, 0, off, data.size)
            block[data.size - off] = 1
            block(block, 0, hibit = 0)
        }
    }

    private fun block(m: ByteArray, off: Int, hibit: Long = 1L shl 24) {
        val s1 = r1 * 5
        val s2 = r2 * 5
        val s3 = r3 * 5
        val s4 = r4 * 5
        h0 += u32(m, off) and 0x3ffffff
        h1 += (u32(m, off + 3) ushr 2) and 0x3ffffff
        h2 += (u32(m, off + 6) ushr 4) and 0x3ffffff
        h3 += (u32(m, off + 9) ushr 6) and 0x3ffffff
        h4 += (u32(m, off + 12) ushr 8) or hibit
        val d0 = h0 * r0 + h1 * s4 + h2 * s3 + h3 * s2 + h4 * s1
        var d1 = h0 * r1 + h1 * r0 + h2 * s4 + h3 * s3 + h4 * s2
        var d2 = h0 * r2 + h1 * r1 + h2 * r0 + h3 * s4 + h4 * s3
        var d3 = h0 * r3 + h1 * r2 + h2 * r1 + h3 * r0 + h4 * s4
        var d4 = h0 * r4 + h1 * r3 + h2 * r2 + h3 * r1 + h4 * r0
        h0 = d0 and 0x3ffffff; d1 += d0 ushr 26
        h1 = d1 and 0x3ffffff; d2 += d1 ushr 26
        h2 = d2 and 0x3ffffff; d3 += d2 ushr 26
        h3 = d3 and 0x3ffffff; d4 += d3 ushr 26
        h4 = d4 and 0x3ffffff
        h0 += (d4 ushr 26) * 5
        h1 += h0 ushr 26; h0 = h0 and 0x3ffffff
    }

    /** finish returns the 16-byte tag. */
    internal fun finish(): ByteArray {
        var c: Long
        c = h1 ushr 26; h1 = h1 and 0x3ffffff; h2 += c
        c = h2 ushr 26; h2 = h2 and 0x3ffffff; h3 += c
        c = h3 ushr 26; h3 = h3 and 0x3ffffff; h4 += c
        c = h4 ushr 26; h4 = h4 and 0x3ffffff; h0 += c * 5
        c = h0 ushr 26; h0 = h0 and 0x3ffffff; h1 += c
        // g = h + 5 - 2^130; take g when it doesn't go negative, in constant time.
        var g0 = h0 + 5; c = g0 ushr 26; g0 = g0 and 0x3ffffff
        var g1 = h1 + c; c = g1 ushr 26; g1 = g1 and 0x3ffffff
        var g2 = h2 + c; c = g2 ushr 26; g2 = g2 and 0x3ffffff
        var g3 = h3 + c; c = g3 ushr 26; g3 = g3 and 0x3ffffff
        val g4 = h4 + c - (1L shl 26)
        val useG = (g4 ushr 63) - 1
        val useH = useG.inv()
        h0 = (h0 and useH) or (g0 and useG)
        h1 = (h1 and useH) or (g1 and useG)
        h2 = (h2 and useH) or (g2 and useG)
        h3 = (h3 and useH) or (g3 and useG)
        h4 = (h4 and useH) or (g4 and useG)
        val w0 = (h0 or (h1 shl 26)) and 0xffffffffL
        val w1 = ((h1 ushr 6) or (h2 shl 20)) and 0xffffffffL
        val w2 = ((h2 ushr 12) or (h3 shl 14)) and 0xffffffffL
        val w3 = ((h3 ushr 18) or (h4 shl 8)) and 0xffffffffL
        val out = ByteArray(16)
        var f = w0 + pad[0]; putIntLE(out, 0, f.toInt())
        f = w1 + pad[1] + (f ushr 32); putIntLE(out, 4, f.toInt())
        f = w2 + pad[2] + (f ushr 32); putIntLE(out, 8, f.toInt())
        f = w3 + pad[3] + (f ushr 32); putIntLE(out, 12, f.toInt())
        return out
    }
}

private fun intLE(b: ByteArray, off: Int): Int =
    (b[off].toInt() and 0xff) or ((b[off + 1].toInt() and 0xff) shl 8) or
        ((b[off + 2].toInt() and 0xff) shl 16) or ((b[off + 3].toInt() and 0xff) shl 24)

private fun u32(b: ByteArray, off: Int): Long = intLE(b, off).toLong() and 0xffffffffL

private fun putIntLE(b: ByteArray, off: Int, v: Int) {
    b[off] = v.toByte()
    b[off + 1] = (v ushr 8).toByte()
    b[off + 2] = (v ushr 16).toByte()
    b[off + 3] = (v ushr 24).toByte()
}
