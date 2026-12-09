package com.debkosh.synckosh

import java.security.SecureRandom
import java.util.Base64

// Base64 without padding, standard and URL alphabets, as Go's encoding/base64 RawStdEncoding and
// RawURLEncoding, and Crockford's base32 without padding, for backup codes.

private val std64 = Base64.getEncoder().withoutPadding()
private val url64 = Base64.getUrlEncoder().withoutPadding()
private val random = SecureRandom()

/** Crockford's base32: digits and capitals without I, L, O and U. */
internal const val CROCKFORD: String = "0123456789ABCDEFGHJKMNPQRSTVWXYZ"

internal fun base64(b: ByteArray): String = std64.encodeToString(b)
internal fun base64URL(b: ByteArray): String = url64.encodeToString(b)

/** Decodes standard base64 without padding; throws IllegalArgumentException on anything else. */
internal fun unbase64(s: String): ByteArray {
    require('=' !in s) { "base64: padding" }
    return Base64.getDecoder().decode(s)
}

internal fun base32Crockford(b: ByteArray): String {
    val s = StringBuilder()
    var acc = 0
    var bits = 0
    for (x in b) {
        acc = (acc shl 8) or (x.toInt() and 0xff)
        bits += 8
        while (bits >= 5) {
            bits -= 5
            s.append(CROCKFORD[(acc shr bits) and 31])
        }
        acc = acc and ((1 shl bits) - 1)
    }
    if (bits > 0) s.append(CROCKFORD[(acc shl (5 - bits)) and 31])
    return s.toString()
}

internal fun utf8(s: String): ByteArray = s.toByteArray(Charsets.UTF_8)
internal fun unutf8(b: ByteArray): String = String(b, Charsets.UTF_8)

/** Lower-case hex of the bytes. */
internal fun hex(b: ByteArray): String {
    val s = StringBuilder(b.size * 2)
    for (x in b) {
        val v = x.toInt() and 0xff
        s.append("0123456789abcdef"[v shr 4]).append("0123456789abcdef"[v and 15])
    }
    return s.toString()
}

/** Cryptographically random bytes. */
internal fun randomBytes(n: Int): ByteArray = ByteArray(n).also { random.nextBytes(it) }
