package com.debkosh.synckosh

import java.security.MessageDigest
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec

// Canonical JSON and items' identities.

/**
 * canonical writes JSON text in one form only, so equal values are equal bytes in any language:
 * RFC 8785's, which is JSON.stringify with object keys in order of their UTF-16 code units.
 */
public fun canonical(json: String): String = Json.parse(json).canonical()

/**
 * sameContent is the identity an item has unless its app says otherwise: its public and private
 * parts, in canonical JSON, as the array [public, private], null for a part it lacks. Two items
 * that hold the same are one thing.
 */
public fun sameContent(it: Item): ByteArray =
    utf8(Json.Arr(listOf(part(it.public) ?: Json.Null, part(it.private) ?: Json.Null)).canonical())

/**
 * identity hashes what makes two items one thing into an item's identity, for the server's index:
 * HMAC-SHA256 under a key made from the data key, so the server learns only that two items match,
 * never what they are. A bucket without a key is plain to the server, and there it is SHA-256.
 */
public fun identity(key: DataKey?, what: ByteArray): String {
    if (key == null) return hex(MessageDigest.getInstance("SHA-256").digest(what))
    return hex(hmac(hmac(key.bytes(), utf8("synckosh identity")), what))
}

internal fun hmac(key: ByteArray, data: ByteArray): ByteArray =
    Mac.getInstance("HmacSHA256").run {
        init(SecretKeySpec(key, "HmacSHA256"))
        doFinal(data)
    }
