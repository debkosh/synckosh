package com.debkosh.synckosh.crypto

/**
 * Argon2id is RFC 9106's Argon2id, version 0x13, with no secret and no associated data: what
 * turns a passphrase into the key that opens a sealed copy. It matches @noble/hashes' argon2id
 * byte for byte. It runs the lanes one after another on this thread, in one array of m KiB that
 * is garbage once it returns.
 */
internal object Argon2id {
    private const val VERSION = 0x13
    private const val TYPE_ID = 2L
    private const val SYNC_POINTS = 4
    private const val WORDS = 128 // 64-bit words in a 1 KiB block

    internal fun hash(password: ByteArray, salt: ByteArray, t: Int, mKiB: Int, p: Int, outLen: Int): ByteArray {
        require(t >= 1) { "t: $t, want at least 1" }
        require(p in 1..0xffffff) { "p: $p, want 1 to 2^24-1" }
        require(mKiB >= 8 * p) { "m: $mKiB KiB, want at least 8p" }
        require(outLen >= 4) { "output: $outLen bytes, want at least 4" }

        val h0 = Blake2b(64).updateInt(p).updateInt(outLen).updateInt(mKiB).updateInt(t)
            .updateInt(VERSION).updateInt(TYPE_ID.toInt())
            .updateInt(password.size).update(password)
            .updateInt(salt.size).update(salt)
            .updateInt(0).updateInt(0) // no secret, no associated data
            .digest()

        val segment = mKiB / (p * SYNC_POINTS)
        val laneLen = segment * SYNC_POINTS
        val blocks = laneLen * p
        val mem = LongArray(blocks * WORDS)

        // The first two blocks of each lane: H'(H0 || LE32(column) || LE32(lane)).
        val seed = h0.copyOf(72)
        val first = ByteArray(1024)
        for (lane in 0 until p) {
            for (col in 0 until 2) {
                putInt(seed, 64, col)
                putInt(seed, 68, lane)
                hPrime(seed, first)
                val base = (lane * laneLen + col) * WORDS
                for (i in 0 until WORDS) mem[base + i] = longLE(first, 8 * i)
            }
        }

        val f = Filler()
        val input = LongArray(WORDS)
        val address = LongArray(WORDS)
        val zero = LongArray(WORDS)
        for (pass in 0 until t) {
            for (slice in 0 until SYNC_POINTS) {
                for (lane in 0 until p) {
                    // Argon2id addresses independently of the data in pass 0's first half.
                    val independent = pass == 0 && slice < SYNC_POINTS / 2
                    if (independent) {
                        input.fill(0)
                        input[0] = pass.toLong(); input[1] = lane.toLong(); input[2] = slice.toLong()
                        input[3] = blocks.toLong(); input[4] = t.toLong(); input[5] = TYPE_ID
                    }
                    var start = 0
                    if (pass == 0 && slice == 0) {
                        start = 2
                        if (independent) nextAddresses(f, input, address, zero)
                    }
                    var cur = lane * laneLen + slice * segment + start
                    var prev = if (cur % laneLen == 0) cur + laneLen - 1 else cur - 1
                    for (i in start until segment) {
                        val rand = if (independent) {
                            if (i % WORDS == 0) nextAddresses(f, input, address, zero)
                            address[i % WORDS]
                        } else {
                            mem[prev * WORDS]
                        }
                        val refLane = if (pass == 0 && slice == 0) lane else ((rand ushr 32) % p).toInt()
                        val refIndex = refIndex(pass, slice, i, segment, laneLen, rand and 0xffffffffL, refLane == lane)
                        f.fill(mem, prev * WORDS, (refLane * laneLen + refIndex) * WORDS, cur * WORDS, xor = pass > 0)
                        cur++
                        prev = cur - 1
                    }
                }
            }
        }

        // The final block is the XOR of each lane's last block.
        val last = LongArray(WORDS)
        for (lane in 0 until p) {
            val base = (lane * laneLen + laneLen - 1) * WORDS
            for (i in 0 until WORDS) last[i] = last[i] xor mem[base + i]
        }
        val lastBytes = ByteArray(1024)
        for (i in 0 until WORDS) for (j in 0 until 8) lastBytes[8 * i + j] = (last[i] ushr (8 * j)).toByte()
        val out = ByteArray(outLen)
        hPrime(lastBytes, out)
        return out
    }

    /** nextAddresses counts input up and makes the next block of addresses, G(0, G(0, input)). */
    private fun nextAddresses(f: Filler, input: LongArray, address: LongArray, zero: LongArray) {
        input[6]++
        f.fill(zero, 0, input, 0, address, 0, xor = false)
        f.fill(zero, 0, address, 0, address, 0, xor = false)
    }

    /** refIndex maps 32 pseudo-random bits to a block of the reference lane, per RFC 9106 3.4.2. */
    private fun refIndex(pass: Int, slice: Int, index: Int, segment: Int, laneLen: Int, rand: Long, sameLane: Boolean): Int {
        val area: Long = if (pass == 0) {
            when {
                slice == 0 -> index - 1L
                sameLane -> slice.toLong() * segment + index - 1
                else -> slice.toLong() * segment + (if (index == 0) -1 else 0)
            }
        } else {
            if (sameLane) laneLen.toLong() - segment + index - 1
            else laneLen.toLong() - segment + (if (index == 0) -1 else 0)
        }
        // rand and area are under 2^32, so the products wrap a Long but ushr reads them unsigned.
        var rel = (rand * rand) ushr 32
        rel = area - 1 - ((area * rel) ushr 32)
        val start = if (pass != 0 && slice != SYNC_POINTS - 1) (slice + 1).toLong() * segment else 0L
        return ((start + rel) % laneLen).toInt()
    }

    /** hPrime is RFC 9106's variable-length hash H' of x, filling out. */
    private fun hPrime(x: ByteArray, out: ByteArray) {
        val len = out.size
        if (len <= 64) {
            Blake2b(len).updateInt(len).update(x).digest(out, 0)
            return
        }
        val r = (len + 31) / 32 - 2
        var v = Blake2b(64).updateInt(len).update(x).digest()
        v.copyInto(out, 0, 0, 32)
        for (i in 1 until r) {
            v = Blake2b.hash(64, v)
            v.copyInto(out, 32 * i, 0, 32)
        }
        Blake2b(len - 32 * r).update(v).digest(out, 32 * r)
    }

    private fun putInt(b: ByteArray, off: Int, v: Int) {
        for (i in 0 until 4) b[off + i] = (v ushr (8 * i)).toByte()
    }

    /** Filler holds the scratch blocks of the compression function G, reused for every block. */
    private class Filler {
        private val r = LongArray(WORDS)
        private val q = LongArray(WORDS)

        fun fill(mem: LongArray, prev: Int, ref: Int, next: Int, xor: Boolean) =
            fill(mem, prev, mem, ref, mem, next, xor)

        /** fill sets next to G(prev, ref), or XORs G into it when xor is set (passes after the first). */
        fun fill(a: LongArray, ao: Int, b: LongArray, bo: Int, out: LongArray, oo: Int, xor: Boolean) {
            for (i in 0 until WORDS) r[i] = a[ao + i] xor b[bo + i]
            r.copyInto(q)
            for (i in 0 until 8) {
                val k = 16 * i
                round(k, k + 1, k + 2, k + 3, k + 4, k + 5, k + 6, k + 7,
                    k + 8, k + 9, k + 10, k + 11, k + 12, k + 13, k + 14, k + 15)
            }
            for (i in 0 until 8) {
                val k = 2 * i
                round(k, k + 1, k + 16, k + 17, k + 32, k + 33, k + 48, k + 49,
                    k + 64, k + 65, k + 80, k + 81, k + 96, k + 97, k + 112, k + 113)
            }
            if (xor) {
                for (i in 0 until WORDS) out[oo + i] = out[oo + i] xor q[i] xor r[i]
            } else {
                for (i in 0 until WORDS) out[oo + i] = q[i] xor r[i]
            }
        }

        /** round is BLAKE2b's round on 16 words of q, with BlaMka's multiplying G. */
        private fun round(
            v0: Int, v1: Int, v2: Int, v3: Int, v4: Int, v5: Int, v6: Int, v7: Int,
            v8: Int, v9: Int, v10: Int, v11: Int, v12: Int, v13: Int, v14: Int, v15: Int,
        ) {
            g(v0, v4, v8, v12); g(v1, v5, v9, v13); g(v2, v6, v10, v14); g(v3, v7, v11, v15)
            g(v0, v5, v10, v15); g(v1, v6, v11, v12); g(v2, v7, v8, v13); g(v3, v4, v9, v14)
        }

        private fun g(a: Int, b: Int, c: Int, d: Int) {
            val q = q
            q[a] = bla(q[a], q[b]); q[d] = java.lang.Long.rotateRight(q[d] xor q[a], 32)
            q[c] = bla(q[c], q[d]); q[b] = java.lang.Long.rotateRight(q[b] xor q[c], 24)
            q[a] = bla(q[a], q[b]); q[d] = java.lang.Long.rotateRight(q[d] xor q[a], 16)
            q[c] = bla(q[c], q[d]); q[b] = java.lang.Long.rotateRight(q[b] xor q[c], 63)
        }

        private fun bla(x: Long, y: Long): Long = x + y + 2 * (x and 0xffffffffL) * (y and 0xffffffffL)
    }
}
