package com.debkosh.synckosh

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * Every vector in testdata/vectors.json, checked as the Go package's vectors_test.go and the
 * TypeScript vectors test check it: the additional data, the box made again from what it opens to
 * with its own nonce, the item opened, the sealed copy opened with its passphrase, a backup code
 * as written and as typed, and items' canonical JSON and identity.
 */
class VectorsTest {
    private val v = Json.parse(File(System.getProperty("synckosh.repo"), "testdata/vectors.json").readText()) as Json.Obj
    private val dk = v["data_key"] as Json.Obj
    private val key = DataKey.from(dk.s("id"), unbase64(dk.s("key")))

    private fun Json.Obj.s(k: String) = (this[k] as Json.Str).value
    private fun same(a: String?, b: String?) = assertEquals(a?.let(::canonical), b?.let(::canonical))

    @Test
    fun sealedItems() {
        for (c in (v["items"] as Json.Arr).items.map { it as Json.Obj }) {
            val it = fromWire(c["item"]!!)
            val sealed = fromWire(c["sealed"]!!)
            val pub = c["public_in_box"] == Json.Bool(true)
            assertEquals(c.s("additional_data"), additional(it, pub))
            val p = Json.parse(sealed.private!!) as Json.Obj
            assertEquals(key.id, p.s("key"))
            assertEquals(pub, p["public"] == Json.Bool(true))
            val box = unbase64(p.s("box"))
            assertEquals(p.s("box"), sealWith(key.bytes(), box.copyOf(24), utf8(c.s("box_opens_to")), utf8(c.s("additional_data"))))
            val opened = key.open(sealed)
            same(it.public, opened.public)
            same(it.private, opened.private)
            // Sealed here and opened again, it is the item.
            val back = key.open(key.seal(it, pub))
            same(it.public, back.public)
            same(it.private, back.private)
            // Changing any field the seal binds makes it fail to open.
            for (changed in listOf(
                sealed.copy(guid = sealed.guid + "x"), sealed.copy(timestamp = sealed.timestamp + 1),
                sealed.copy(deleted = !sealed.deleted), sealed.copy(base = sealed.base + 1), sealed.copy(collection = "other"),
            )) {
                assertThrows(SynckoshException::class.java) { key.open(changed) }
            }
        }
    }

    @Test
    fun sealedCopy() {
        val sc = v["sealed_copy"] as Json.Obj
        val it = fromWire(sc["item"]!!)
        val got = openSealedCopy(it, sc.s("passphrase"))
        assertEquals(key.id, got.id)
        assertTrue(got.bytes().contentEquals(key.bytes()))
        assertThrows(PassphraseException::class.java) { openSealedCopy(it, sc.s("passphrase") + "!") }
    }

    @Test
    fun backupCode() {
        val bc = v["backup_code"] as Json.Obj
        assertEquals(bc.s("code"), base32Crockford(unbase64(bc.s("bytes"))).chunked(4).joinToString("-"))
        val typed = (bc["typed_as"] as Json.Arr).items.map { (it as Json.Str).value }
        for (t in listOf(bc.s("code")) + typed) assertEquals(t, bc.s("code"), normalizeCode(t))
        for (s in (bc["not_codes"] as Json.Arr).items.map { (it as Json.Str).value }) assertNull(s, normalizeCode(s))
        val item = fromWire(bc["item"]!!)
        val info = readCopy(item)
        assertTrue(info.backupCode)
        assertEquals("Backup, 22 Nov", info.label)
        assertEquals(1763769600000, info.created)
        assertEquals(key.id, openSealedCopy(item, typed[0]).id)
    }

    @Test
    fun identities() {
        for (c in (v["identities"] as Json.Arr).items.map { it as Json.Obj }) {
            val can = sameContent(Item("c", "d", "g", public = partText(c["public"]), private = partText(c["private"])))
            assertEquals(c.s("canonical"), unutf8(can))
            assertEquals(c.s("identity"), identity(key, can))
            assertEquals(c.s("identity_without_key"), identity(null, can))
        }
    }
}
