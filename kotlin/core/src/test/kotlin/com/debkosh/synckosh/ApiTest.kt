package com.debkosh.synckosh

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Base64

/** The API without a server: encodings, JSON, guids, the clock, names, sealing, sealed copies and a replica's own edits. */
class ApiTest {
    @Test
    fun encodingsAreGos() {
        for (len in 0 until 40) {
            val b = ByteArray(len) { i -> ((i * 37 + len) and 0xff).toByte() }
            assertEquals(Base64.getEncoder().encodeToString(b).trimEnd('='), base64(b))
            assertEquals(Base64.getUrlEncoder().encodeToString(b).trimEnd('='), base64URL(b))
            assertTrue(unbase64(base64(b)).contentEquals(b))
        }
        assertEquals("ZW010", base32Crockford(byteArrayOf(0xff.toByte(), 0, 0x10)))
        assertThrows(IllegalArgumentException::class.java) { unbase64("QQ==") }
        assertThrows(IllegalArgumentException::class.java) { unbase64("Q") }
    }

    @Test
    fun jsonIsJavaScripts() {
        // Numbers as JavaScript writes them, in canonical JSON.
        val cases = mapOf(
            "1" to "1", "1.0" to "1", "-0" to "0", "100" to "100", "1e2" to "100", "1.5" to "1.5", "0.1" to "0.1",
            "1e21" to "1e+21", "1e20" to "100000000000000000000", "123456789012345678901" to "123456789012345680000",
            "0.000001" to "0.000001", "0.0000001" to "1e-7", "1.5e-7" to "1.5e-7", "-2.5e30" to "-2.5e+30",
            "0.30000000000000004" to "0.30000000000000004", "5e-324" to "5e-324", "1.7976931348623157e308" to "1.7976931348623157e+308",
            "12345678901234567890" to "12345678901234567000", "4.35" to "4.35", "9007199254740993" to "9007199254740992",
        )
        for ((given, want) in cases) assertEquals(given, want, canonical(given))
        assertEquals("""{"a":[1,{"b":null,"c":"é\n"}],"b":true}""", canonical("""{ "b": true, "a": [1.0, {"c": "é\n", "b": null}] }"""))
        // Keys in order of UTF-16 code units: an astral character before U+FFFF's.
        assertEquals("{\"😀\":1,\"￿\":2}", canonical("{\"￿\":2,\"😀\":1}"))
        assertEquals("\"\\u001f\\ud800\"", Json.Str("\u001f\uD800").write())
        assertEquals("""{"a":2}""", Json.parse("""{"a":1,"a":2}""").write())
        for (bad in listOf("", "{", "[1,]", "01", "1.", "\"\u0001\"", "nul", "{} x", "'a'", "NaN", "1e400")) {
            assertThrows(bad, IllegalArgumentException::class.java) { Json.parse(bad) }
        }
    }

    @Test
    fun guidsAreUUIDv7AndSortByWhenMade() {
        val gs = List(5000) { newGUID() }
        val re = Regex("^[0-9a-f]{8}-[0-9a-f]{4}-7[0-9a-f]{3}-[89ab][0-9a-f]{3}-[0-9a-f]{12}$")
        for (g in gs) assertTrue(g, re.matches(g))
        for (i in 1 until gs.size) assertTrue(gs[i - 1] < gs[i])
        assertTrue(Math.abs(gs[0].replace("-", "").substring(0, 12).toLong(16) - System.currentTimeMillis()) < 5000)
    }

    @Test
    fun theClockNeverGoesBack() {
        var wall = 1000L
        val c = Clock { wall }
        assertEquals(1000, c.now())
        assertEquals(1001, c.now())
        c.observe(5000)
        assertEquals(5001, c.now())
        c.observe(wall + Clock.MAX_AHEAD + 1) // too far ahead: ignored
        assertEquals(5001, c.last())
        wall = 10000
        assertEquals(10000, c.now())
        c.reset(2000)
        assertEquals(10000, c.now())
    }

    @Test
    fun valid() {
        val ok = Item("bookmarks", "bookmark", newGUID(), timestamp = 1)
        valid(ok)
        val cut = Item(LIBRARY_COLLECTION, DELETE_BEFORE_DATATYPE, deleteBeforeGUID("history"), timestamp = 1, public = """{"collection":"history","before":5}""")
        valid(cut)
        assertEquals(Cutoff("history", 5), cutoff(cut))
        valid(Item(LIBRARY_COLLECTION, SEALED_KEY_DATATYPE, newGUID(), timestamp = 1))
        for (mine in listOf(ok.copy(guid = "_x"), ok.copy(guid = "setting:theme"), ok.copy(datatype = SEALED_KEY_DATATYPE))) valid(mine)
        for (bad in listOf(
            ok.copy(collection = "Bookmarks"), ok.copy(collection = "_x"), ok.copy(datatype = "_x"), ok.copy(guid = "a b"),
            ok.copy(guid = ""), ok.copy(timestamp = 0), ok.copy(collection = LIBRARY_COLLECTION),
        )) {
            assertThrows(bad.toString(), IllegalArgumentException::class.java) { valid(bad) }
        }
        for (bad in listOf(
            cut.copy(deleted = true), cut.copy(guid = newGUID()), cut.copy(public = """{"collection":"history"}"""),
            cut.copy(public = """{"before":5}"""),
            cut.copy(guid = deleteBeforeGUID(LIBRARY_COLLECTION), public = """{"collection":"$LIBRARY_COLLECTION","before":5}"""),
        )) {
            assertThrows(bad.toString(), IllegalArgumentException::class.java) { valid(bad) }
        }
        assertTrue(validName(LIBRARY_COLLECTION) && validName("a.b") && !validName("_x") && !validName(".x"))
    }

    @Test
    fun itemsDropFieldsTheyDoNotKnow() {
        val w = """{"collection":"c","datatype":"d","guid":"g","timestamp":1,"deleted":false,"later":{"x":[1]},"sequence":4,"deleted_at":9}"""
        val it = fromWire(Json.parse(w))
        assertEquals(9, it.deletedAt)
        assertEquals("""{"collection":"c","datatype":"d","deleted":false,"deleted_at":9,"guid":"g","sequence":4,"timestamp":1}""", toWire(it).write())
        assertThrows(IllegalArgumentException::class.java) { fromWire(Json.parse(w.replace("\"timestamp\":1", "\"timestamp\":\"1\""))) }
    }

    @Test
    fun sealBindsTheItemAndTheLibrarysItemsCarryTheirPublicPart() {
        val key = DataKey.create()
        val other = DataKey.create()
        val it = Item("notes", "note", newGUID(), timestamp = 5, public = """{"a":1}""", private = """{"b":2}""")
        val s = key.seal(it)
        assertEquals(it, key.open(s))
        assertThrows(UnknownKeyException::class.java) { other.open(s) }
        assertThrows(NotSealedException::class.java) { key.open(it) }
        // Without the public part in the box the server can change it; with it, the box's copy wins.
        assertEquals("""{"a":2}""", key.open(s.copy(public = """{"a":2}""")).public)
        val sp = key.seal(it, true)
        assertEquals("""{"a":1}""", key.open(sp.copy(public = """{"a":2}""")).public)
        val lib = key.seal(it.copy(collection = LIBRARY_COLLECTION, datatype = DELETE_BEFORE_DATATYPE, guid = deleteBeforeGUID("h"), public = """{"collection":"h","before":1}"""))
        assertEquals(Json.Bool(true), (Json.parse(lib.private!!) as Json.Obj)["public"])
    }

    @Test
    fun sealedCopiesAndBackupCodes() {
        val key = DataKey.create()
        val (code, copy) = key.backupCode("Backup")
        assertTrue(code, Regex("^[0-9A-HJKMNP-TV-Z]{4}(-[0-9A-HJKMNP-TV-Z]{4}){5}$").matches(code))
        assertEquals(code, normalizeCode(code.lowercase().replace("-", " ")))
        assertTrue(readCopy(copy).backupCode)
        assertTrue(Math.abs(readCopy(copy).created - System.currentTimeMillis()) < 60_000)
        assertEquals(LIBRARY_COLLECTION, copy.collection)
        assertEquals(SEALED_KEY_DATATYPE, copy.datatype)
        val sealed = key.seal(copy.copy(guid = newGUID(), timestamp = 1))
        val got = openSealedCopy(sealed, code.replace("-", "").lowercase())
        assertEquals(key.id, got.id)
        assertTrue(got.bytes().contentEquals(key.bytes()))
        assertThrows(PassphraseException::class.java) { openSealedCopy(sealed, "wrong") }
        // Settings no honest writer makes are refused before any work.
        val pub = Json.parse(sealed.public!!) as Json.Obj
        for ((k, bad) in listOf("kdf" to Json.Str("scrypt"), "t" to Json.num(11), "p" to Json.num(0), "m" to Json.num(1L shl 20), "salt" to Json.Str("QUJD"))) {
            val changed = sealed.copy(public = Json.Obj(pub.fields + (k to bad)).write())
            val e = assertThrows(SynckoshException::class.java) { openSealedCopy(changed, code) }
            assertTrue(e.message, e.message!!.contains("sealed key"))
        }
        // A copy the key's holder didn't seal is refused even with the right passphrase.
        val e = assertThrows(SynckoshException::class.java) {
            openSealedCopy(sealed.copy(private = DataKey.create().seal(sealed).private), code)
        }
        assertTrue(e.message, e.message!!.contains("not sealed by its own key"))
    }

    @Test
    fun aReplicaRecordsEditsHereWithoutAServer() {
        val local = MemoryLocal()
        val r = Replica.open(Config(local, key = DataKey.create()))
        val mine = Item("todos", "todo", newGUID(), public = """{ "order": "V" }""", private = """{"text":"milk"}""")
        val (put) = r.put(mine)
        assertEquals("""{"order":"V"}""", put.public)
        assertEquals("""{"text":"milk"}""", r.get("todos", put.guid)!!.private)
        assertEquals(1, r.items("todos").size)
        assertEquals(1, local.pending().size)
        assertThrows(NoServerException::class.java) { r.sync() }
        assertThrows(PutException::class.java) { r.put(Item("Todos", "todo", newGUID())) }
        val big = assertThrows(PutException::class.java) { r.put(Item("todos", "todo", newGUID(), private = "\"" + "x".repeat(1 shl 20) + "\"")) }
        assertTrue(big.message, big.message!!.contains("over the item limit"))
        assertThrows(PutException::class.java) { r.put(Item("todos", "todo", newGUID(), private = "{not json")) }
        // A put with bad items stores none, and names every one by its place in the call.
        val good = Item("todos", "todo", newGUID())
        val e = assertThrows(PutException::class.java) {
            r.put(good, Item("todos", "todo", ""), good.copy(guid = "todo 1"), good, good.copy(collection = "Todos"))
        }
        assertEquals(listOf(1 to "", 2 to "todo 1", 4 to good.guid), e.items.map { it.index to it.guid })
        assertEquals(1, local.pending().size)
        r.delete("todos", put.guid)
        assertEquals(0, r.items("todos").size)
        assertTrue(r.get("todos", put.guid)!!.deleted)
        val lockedGUID = newGUID()
        local.put(listOf(Entry(Item("todos", "todo", lockedGUID, timestamp = 1), locked = true)))
        val le = assertThrows(PutException::class.java) { r.put(Item("todos", "todo", lockedGUID)) }
        assertTrue(le.items[0].error is LockedException)
        assertThrows(LockedException::class.java) { r.get("todos", lockedGUID) }
        assertEquals(1, r.locked("todos").size)
        // The clock carries over a restart.
        val again = Replica.open(Config(local))
        val (next) = again.put(Item("todos", "todo", newGUID()))
        assertTrue(next.timestamp > put.timestamp)
        assertNotEquals(0, next.timestamp)
        assertFalse(next.deleted)
    }
}
