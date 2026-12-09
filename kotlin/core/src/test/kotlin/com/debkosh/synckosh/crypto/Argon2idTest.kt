package com.debkosh.synckosh.crypto

import org.junit.Assert.assertEquals
import org.junit.Test

/** Known answers from @noble/hashes' argon2id, which the TS client uses, with no secret or AD. */
class Argon2idTest {
    private fun hash(pw: String, salt: String, t: Int, m: Int, p: Int, len: Int) =
        toHex(Argon2id.hash(pw.toByteArray(), salt.toByteArray(), t, m, p, len))

    @Test
    fun small() {
        assertEquals(
            "16a1a498734609dd01456da406de9f3d9da93e6c86c300a12fc1465214ce4922",
            hash("password", "somesalt", 2, 64, 1, 32),
        )
    }

    @Test
    fun fourLanes() {
        assertEquals(
            "079f6391325e5abd176a714532606b86314eefcbab56837ddcff0a4dfd7b0436",
            hash("password", "somesalt", 3, 256, 4, 32),
        )
    }

    @Test
    fun longOutput() {
        // 80 bytes takes H''s long form for the tag; m = 8p is the least memory there is.
        assertEquals(
            "65cd937cadd57d9f83804af1e03480180231e1028d2c4a0ab9c408030f0b1ac0c18f20708d155eb1eabe1b45c95fc10b" +
                "3f71bdddbfc039df01e6777b106cc08eaa1efefd4037f4c246b4c13ec2f44145",
            hash("correct horse battery staple", "saltsaltsaltsalt", 1, 32, 4, 80),
        )
    }

    @Test
    fun production() {
        // t=3, m=64 MiB, p=4: what new sealed copies use.
        val start = System.nanoTime()
        assertEquals(
            "661fefbd6f29bcbc8f4646abc32a9d7a4645bb5c059537f8a5587f31adbecccd",
            hash("password", "somesalt", 3, 65536, 4, 32),
        )
        println("Argon2id t=3 m=65536 p=4: ${(System.nanoTime() - start) / 1_000_000} ms")
    }
}
