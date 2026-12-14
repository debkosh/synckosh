package com.debkosh.synckosh

import com.debkosh.synckosh.crypto.Argon2id
import com.debkosh.synckosh.crypto.XChaCha20Poly1305
import com.debkosh.synckosh.crypto.XChaCha20Poly1305.KEY_SIZE
import com.debkosh.synckosh.crypto.XChaCha20Poly1305.NONCE_SIZE
import java.security.MessageDigest

/** SynckoshException is the library's own failures; the ones a device acts on have their own subclasses. */
public open class SynckoshException(message: String, cause: Throwable? = null) : Exception(message, cause)

/** PassphraseException: no sealed copy opens with this passphrase. */
public class PassphraseException : SynckoshException("wrong passphrase")

/** UnknownKeyException: the item is sealed with a key this device doesn't have. */
public class UnknownKeyException(what: String, public val keyId: String) :
    SynckoshException("$what: sealed with a key this device doesn't have ($keyId)")

/** NotSealedException: the item is not sealed. */
public class NotSealedException(what: String) : SynckoshException("$what: not sealed")

/** Seals plain under key with a random nonce: base64 of the nonce and the ciphertext. */
internal fun seal(key: ByteArray, plain: ByteArray, ad: ByteArray): String = sealWith(key, randomBytes(NONCE_SIZE), plain, ad)

internal fun sealWith(key: ByteArray, nonce: ByteArray, plain: ByteArray, ad: ByteArray): String =
    base64(nonce + XChaCha20Poly1305.seal(key, nonce, plain, ad))

/** Opens what seal made; throws if it doesn't open. */
internal fun open(key: ByteArray, sealed: String, ad: ByteArray): ByteArray {
    val b = unbase64(sealed)
    if (b.size < NONCE_SIZE) throw SynckoshException("sealed data too short")
    return XChaCha20Poly1305.open(key, b.copyOfRange(0, NONCE_SIZE), b.copyOfRange(NONCE_SIZE, b.size), ad)
}

/**
 * What an item's seal binds outside the box: every field the device wrote, one per line. Valid
 * names hold no newline, so the text can't be read two ways.
 */
internal fun additional(it: Item, pub: Boolean): String = listOf(
    it.collection, it.datatype, it.guid, it.timestamp.toString(), if (it.deleted) "1" else "0",
    if (it.base != 0L) it.base.toString() else "", if (pub) "1" else "0",
).joinToString("\n")

private fun what(it: Item) = "${it.collection} ${it.guid}"

// Argon2id settings for new sealed copies: RFC 9106's second recommended option.
private const val ARGON_TIME = 3
private const val ARGON_MEM_KB = 64 * 1024
private const val ARGON_PAR = 4

/** The settings of a sealed copy's public part, read before anything in it is verified. */
private class SealedKey(val p: Json.Obj) {
    val code get() = p["code"] == Json.Bool(true)
    val key get() = (p["key"] as? Json.Str)?.value ?: ""
    val box get() = (p["box"] as? Json.Str)?.value ?: ""
    fun int(name: String) = (p[name] as? Json.Num)?.toSafeLong()

    /**
     * check refuses settings no honest writer makes, before a joining device spends time or memory
     * on them: it reads them before it can verify anything. It returns the salt.
     */
    fun check(): ByteArray {
        val t = int("t") ?: -1
        val m = int("m") ?: -1
        val par = int("p") ?: -1
        val kdf = p["kdf"]
        if (kdf != Json.Str("argon2id")) throw SynckoshException("sealed key: kdf ${kdf?.write()}, want argon2id")
        if (t !in 1..10) throw SynckoshException("sealed key: t ${p["t"]?.write()}, want 1 to 10")
        if (par !in 1..16) throw SynckoshException("sealed key: p ${p["p"]?.write()}, want 1 to 16")
        if (m < 8 * par || m > 256 * 1024) throw SynckoshException("sealed key: m ${p["m"]?.write()} KiB, want 8p to 262144")
        val salt = runCatching { unbase64((p["salt"] as? Json.Str)?.value ?: "") }.getOrDefault(ByteArray(0))
        if (salt.size < 8 || salt.size > 64) throw SynckoshException("sealed key: salt, want 8 to 64 bytes")
        return salt
    }

    /**
     * wrapKey turns what a person typed into the key that opens box. A backup code's copy takes
     * the code in its written form, so a code typed in lowercase, without its dashes or with a
     * look-alike letter opens it too.
     */
    fun wrapKey(passphrase: String, salt: ByteArray): ByteArray {
        val typed = if (code) normalizeCode(passphrase) ?: passphrase else passphrase
        return Argon2id.hash(utf8(typed), salt, int("t")!!.toInt(), int("m")!!.toInt(), int("p")!!.toInt(), KEY_SIZE)
    }

    companion object {
        fun of(it: Item): SealedKey? = (runCatching { part(it.public) }.getOrNull() as? Json.Obj)?.let(::SealedKey)
    }
}

/** CODE_BITS is how much a backup code holds: 24 characters of 5 bits, in 6 groups of 4. */
public const val CODE_BITS: Int = 120

/**
 * normalizeCode puts what a person typed as a backup code in its written form, as
 * 7K4Q-M2XH-9RTD-WC6F-3NVA-8PSE: upper case, the look-alikes O as 0 and I and L as 1, and spaces
 * and dashes anywhere. It returns null for text that isn't 24 such characters.
 */
public fun normalizeCode(s: String): String? {
    if (s.any { it.code > 0x7f }) return null
    val chars = s.uppercase().replace("-", "").replace(" ", "").replace('O', '0').replace('I', '1').replace('L', '1')
    if (chars.length != CODE_BITS / 5 || !chars.all { it in CROCKFORD }) return null
    return chars.chunked(4).joinToString("-")
}

/** A backup code, to show once, and its sealed copy. */
public data class BackupCode(val code: String, val copy: Item)

/** DataKey seals every item in a bucket. */
public class DataKey private constructor(public val id: String, private val key: ByteArray) {
    /**
     * bytes returns the key, only for the device to keep in its own key store, such as the
     * Android Keystore. It is never shown, exported or put in a QR code: a person only ever sees
     * a passphrase that opens a sealed copy.
     */
    public fun bytes(): ByteArray = key.copyOf()

    /**
     * seal returns the item with its private part sealed, an empty one included, bound to every
     * other field the device wrote, so the server can't alter, forge or move it unnoticed. With
     * pub, the box also holds a copy of the public part, and a device that opens it uses that
     * copy. The library's own items are always sealed with their public part.
     */
    public fun seal(it: Item, pub: Boolean = false): Item {
        val withPub = pub || it.collection == LIBRARY_COLLECTION
        val plain = if (withPub) "[${json(it.public)},${json(it.private)}]" else json(it.private)
        val fields = linkedMapOf<String, Json>(
            "key" to Json.Str(id),
            "box" to Json.Str(seal(key, utf8(plain), utf8(additional(it, withPub)))),
        )
        if (withPub) fields["public"] = Json.Bool(true)
        return it.copy(private = Json.Obj(fields).write())
    }

    /**
     * open returns the item with its private part opened, and its public part taken from the box
     * when the box holds one. It throws NotSealedException for an item that isn't sealed,
     * UnknownKeyException for one sealed under another key, and a SynckoshException for a seal
     * that doesn't open, which means the item was changed after it was sealed.
     */
    public fun open(it: Item): Item {
        val p = runCatching { part(it.private) }.getOrNull() as? Json.Obj
        val k = (p?.get("key") as? Json.Str)?.value
        val box = (p?.get("box") as? Json.Str)?.value
        val pubField = p?.get("public")
        if (p == null || k.isNullOrEmpty() || box.isNullOrEmpty() || (pubField != null && pubField !is Json.Bool)) {
            throw NotSealedException(what(it))
        }
        if (k != id) throw UnknownKeyException(what(it), k)
        val pub = pubField == Json.Bool(true)
        if (!pub && it.collection == LIBRARY_COLLECTION) {
            throw SynckoshException("${what(it)}: the library's items are sealed with their public part")
        }
        val plain = try {
            Json.parse(unutf8(open(key, box, utf8(additional(it, pub)))))
        } catch (e: Exception) {
            throw SynckoshException("${what(it)}: seal doesn't open: ${e.message}", e)
        }
        if (!pub) return it.copy(private = partText(plain))
        if (plain !is Json.Arr || plain.items.size != 2) {
            throw SynckoshException("${what(it)}: box doesn't hold the public and private parts")
        }
        return it.copy(public = partText(plain.items[0]), private = partText(plain.items[1]))
    }

    /**
     * sealedCopy seals the data key with a passphrase, as a new item for LIBRARY_COLLECTION with
     * its own guid, to put as any item. A bucket can have several, one per passphrase. It runs
     * Argon2id over 64 MiB, so call it off the main thread.
     */
    public fun sealedCopy(passphrase: String, label: String): Item = sealedCopy(passphrase, label, false)

    private fun sealedCopy(passphrase: String, label: String, code: Boolean): Item {
        val salt = randomBytes(16)
        val fields = linkedMapOf<String, Json>("label" to Json.Str(label))
        if (code) fields["code"] = Json.Bool(true)
        fields["created"] = Json.num(System.currentTimeMillis())
        fields["key"] = Json.Str(id)
        fields["kdf"] = Json.Str("argon2id")
        fields["t"] = Json.num(ARGON_TIME.toLong())
        fields["m"] = Json.num(ARGON_MEM_KB.toLong())
        fields["p"] = Json.num(ARGON_PAR.toLong())
        fields["salt"] = Json.Str(base64(salt))
        val wrap = SealedKey(Json.Obj(fields)).wrapKey(passphrase, salt)
        fields["box"] = Json.Str(seal(wrap, key, utf8(id)))
        return Item(LIBRARY_COLLECTION, SEALED_KEY_DATATYPE, newGUID(), public = Json.Obj(fields).write())
    }

    /**
     * backupCode makes a random passphrase of 120 bits, written as 7K4Q-M2XH-9RTD-WC6F-3NVA-8PSE,
     * for a person to write down or scan, with its sealed copy. It is a passphrase like any other,
     * and join, openSealedCopy and unlocks take it as a person types it. Deleting the copy removes
     * the code without changing the data key.
     */
    public fun backupCode(label: String): BackupCode {
        val code = base32Crockford(randomBytes(CODE_BITS / 8)).chunked(4).joinToString("-")
        return BackupCode(code, sealedCopy(code, label, true))
    }

    /** unlocks says whether a passphrase opens a sealed copy, as a device holds it, to this key. */
    public fun unlocks(it: Item, passphrase: String): Boolean {
        val p = SealedKey.of(it) ?: return false
        if (it.deleted || p.key != id) return false
        return try {
            val raw = open(p.wrapKey(passphrase, p.check()), p.box, utf8(id))
            MessageDigest.isEqual(raw, key)
        } catch (e: Exception) {
            false
        }
    }

    override fun toString(): String = "DataKey($id)"

    public companion object {
        /** create makes the key for a new bucket. */
        public fun create(): DataKey = DataKey("k_" + base64URL(randomBytes(8)), randomBytes(KEY_SIZE))

        /** from rebuilds a key the device kept. */
        public fun from(id: String, bytes: ByteArray): DataKey {
            require(bytes.size == KEY_SIZE) { "data key is ${bytes.size} bytes, want $KEY_SIZE" }
            return DataKey(id, bytes.copyOf())
        }
    }
}

/** CopyInfo is what a sealed copy says of itself, readable without its passphrase. */
public data class CopyInfo(
    val label: String,
    /** The id of the data key it holds. */
    val keyId: String,
    /** A backup code's copy, not a passphrase's. */
    val backupCode: Boolean,
    /** When it was made, in Unix milliseconds; 0 for a copy that doesn't say. */
    val created: Long,
)

/** readCopy reads a sealed copy's label, key id, kind and creation time. */
public fun readCopy(it: Item): CopyInfo {
    val p = SealedKey.of(it)
    if (it.collection != LIBRARY_COLLECTION || it.datatype != SEALED_KEY_DATATYPE || p == null) {
        throw SynckoshException("${what(it)}: not a sealed copy")
    }
    val label = p.p["label"].let { if (it is Json.Str) it.value else it?.write() ?: "" }
    return CopyInfo(label, p.key, p.code, p.int("created") ?: 0)
}

/**
 * openSealedCopy opens a sealed copy, as the server sent it, with its passphrase. The key it
 * opens must also open the item's own seal, which proves a holder of that key wrote the copy.
 * It throws PassphraseException when the passphrase doesn't open it. It runs Argon2id, so call
 * it off the main thread.
 */
public fun openSealedCopy(it: Item, passphrase: String): DataKey {
    if (it.collection != LIBRARY_COLLECTION || it.datatype != SEALED_KEY_DATATYPE) throw SynckoshException("${what(it)}: not a sealed copy")
    if (it.deleted) throw SynckoshException("${it.guid}: the sealed copy was removed")
    val p = SealedKey.of(it) ?: throw SynckoshException("sealed key: public part is not an object")
    val salt = p.check()
    val raw = try {
        open(p.wrapKey(passphrase, salt), p.box, utf8(p.key))
    } catch (e: Exception) {
        throw PassphraseException()
    }
    val key = DataKey.from(p.key, raw)
    try {
        key.open(it)
    } catch (e: Exception) {
        throw SynckoshException("sealed key: not sealed by its own key: ${e.message}", e)
    }
    return key
}
