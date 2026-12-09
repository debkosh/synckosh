package com.debkosh.synckosh.crypto

import org.junit.Assert.assertEquals
import org.junit.Test

class Blake2bTest {
    @Test
    fun rfc7693() {
        // RFC 7693 Appendix A
        assertEquals(
            "ba80a53f981c4d0d6a2797b69f12f6e94c212f14685ac4b74b12bb6fdbffa2d1" +
                "7d87c5392aab792dc252d5de4533cc9518d38aa8dbf1925ab92386edd4009923",
            toHex(Blake2b.hash(64, "abc".toByteArray())),
        )
    }

    @Test
    fun empty() {
        assertEquals(
            "786a02f742015903c6c6fd852552d272912f4740e15847618a86e217f71f5419" +
                "d25e1031afee585313896444934eb04b903a685b1448b755d56f701afe9be2ce",
            toHex(Blake2b.hash(64, ByteArray(0))),
        )
    }

    @Test
    fun blockEdges() {
        // 32-byte digests from Python's hashlib.blake2b, around the 128-byte block, each also fed
        // in uneven pieces: a full last block must still be held back for the final flag.
        val want = mapOf(
            127 to "4ff62e7c4c43fe101a078479c48836be4907d9d498dcc577ca89d694b2c11f9b",
            128 to "14696d2a98d9f8a280da8b132b1045b345e1033759c6b02fcc4ee885c8ae7c37",
            129 to "3934215260b1039be9d9d2b073b059bcd50120c327a22af93eb4d98cf821c14c",
            256 to "3d0cb2693dfbac42af5a6cc960953fea8714aa39c4bcd054ef61d6b5e98ade4a",
            300 to "91ccce0ba9e15867934e70e07d8d4af1270ec75748be56a3f48f5bc8b6c3967d",
        )
        for ((n, hex) in want) {
            val data = ByteArray(n) { (it * 7).toByte() }
            assertEquals("$n bytes", hex, toHex(Blake2b.hash(32, data)))
            val h = Blake2b(32)
            var off = 0
            var step = 1
            while (off < n) {
                val len = minOf(step, n - off)
                h.update(data, off, len)
                off += len
                step = step * 3 + 1
            }
            assertEquals("$n bytes in pieces", hex, toHex(h.digest()))
        }
    }
}
