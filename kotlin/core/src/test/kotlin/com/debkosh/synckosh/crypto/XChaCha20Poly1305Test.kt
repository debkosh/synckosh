package com.debkosh.synckosh.crypto

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Test
import java.security.GeneralSecurityException

class XChaCha20Poly1305Test {
    @Test
    fun hChaCha20() {
        // draft-irtf-cfrg-xchacha-03 2.2.1
        val key = unhex("000102030405060708090a0b0c0d0e0f101112131415161718191a1b1c1d1e1f")
        val nonce = unhex("000000090000004a0000000031415927")
        assertEquals(
            "82413b4227b27bfed30e42508a877d73a0f9e4d58a74a853c12ec41326d3ecdc",
            toHex(ChaCha20.hChaCha20(key, nonce)),
        )
    }

    @Test
    fun poly1305() {
        // RFC 8439 2.5.2
        val mac = Poly1305(unhex("85d6be7857556d337f4452fe42d506a80103808afb0db2fd4abff6af4149f51b"))
        mac.update("Cryptographic Forum Research Group".toByteArray())
        assertEquals("a8061dc1305136c6c22b8baf0c0127a9", toHex(mac.finish()))
    }

    @Test
    fun draftVector() {
        // draft-irtf-cfrg-xchacha-03 A.3.1
        val plain = ("Ladies and Gentlemen of the class of '99: If I could offer you only one tip for the " +
            "future, sunscreen would be it.").toByteArray()
        val ad = unhex("50515253c0c1c2c3c4c5c6c7")
        val key = unhex("808182838485868788898a8b8c8d8e8f909192939495969798999a9b9c9d9e9f")
        val nonce = unhex("404142434445464748494a4b4c4d4e4f5051525354555657")
        val box = unhex(
            "bd6d179d3e83d43b9576579493c0e939572a1700252bfaccbed2902c21396cbb" +
                "731c7f1b0b4aa6440bf3a82f4eda7e39ae64c6708c54c216cb96b72e1213b452" +
                "2f8c9ba40db5d945b11b69b982c1bb9e3f3fac2bc369488f76b2383565d3fff9" +
                "21f9664c97637da9768812f615c68b13b52e" +
                "c0875924c1c7987947deafd8780acf49",
        )
        assertEquals(toHex(box), toHex(XChaCha20Poly1305.seal(key, nonce, plain, ad)))
        assertArrayEquals(plain, XChaCha20Poly1305.open(key, nonce, box, ad))
    }

    @Test
    fun nobleVector() {
        // @noble/ciphers xchacha20poly1305: 150 bytes, two full blocks and a partial one.
        val key = unhex("070a0d101316191c1f2225282b2e3134373a3d404346494c4f5255585b5e6164")
        val nonce = unhex("070c11161b20252a2f34393e43484d52575c61666b70757a")
        val ad = "synckosh test ad".toByteArray()
        val plain = ByteArray(150) { (it * 11 + 7).toByte() }
        val box = unhex(
            "d5d7d483469e3ae99315faf3c962fc114484031ba6c9bf03678b9a455429606ed3807f516ce4b64125eb8d1dc405d080" +
                "45014a8acbe5ae6a24806eff0a29b319074da239e04a2b1da8b0a61f1a00a2cb6e0c036eb64f8d432eba81eec0efe58f" +
                "c659000d4f45251a25d76b0770b75508517cf82dc4c23be715a36ee57c5f0723eca4088f6cb9f5987035632cc5f2a687" +
                "4fe7e8eb0642961cabb288d317d8b93d8738c96f3b74",
        )
        assertEquals(toHex(box), toHex(XChaCha20Poly1305.seal(key, nonce, plain, ad)))
        assertArrayEquals(plain, XChaCha20Poly1305.open(key, nonce, box, ad))
    }

    @Test
    fun emptyRoundTrip() {
        val key = ByteArray(32) { it.toByte() }
        val nonce = ByteArray(24) { (it + 100).toByte() }
        val box = XChaCha20Poly1305.seal(key, nonce, ByteArray(0), ByteArray(0))
        assertEquals(16, box.size)
        assertArrayEquals(ByteArray(0), XChaCha20Poly1305.open(key, nonce, box, ByteArray(0)))
    }

    @Test
    fun tamperedFailsToOpen() {
        val key = ByteArray(32) { it.toByte() }
        val nonce = ByteArray(24) { (it + 100).toByte() }
        val ad = "ad".toByteArray()
        val box = XChaCha20Poly1305.seal(key, nonce, "hello, world".toByteArray(), ad)
        val cases = mapOf(
            "tag" to { b: ByteArray -> b[b.size - 1] = (b[b.size - 1].toInt() xor 1).toByte() },
            "ciphertext" to { b: ByteArray -> b[0] = (b[0].toInt() xor 0x80).toByte() },
        )
        for ((what, change) in cases) {
            val bad = box.copyOf().also(change)
            assertThrows(what) { XChaCha20Poly1305.open(key, nonce, bad, ad) }
        }
        assertThrows("ad") { XChaCha20Poly1305.open(key, nonce, box, "aD".toByteArray()) }
        assertThrows("no ad") { XChaCha20Poly1305.open(key, nonce, box, ByteArray(0)) }
        assertThrows("nonce") { XChaCha20Poly1305.open(key, nonce.copyOf().also { it[23] = 0 }, box, ad) }
        assertThrows("short") { XChaCha20Poly1305.open(key, nonce, box.copyOf(15), ad) }
    }

    private fun assertThrows(what: String, f: () -> Unit) {
        try {
            f()
        } catch (e: GeneralSecurityException) {
            return
        }
        throw AssertionError("$what: opened")
    }
}
