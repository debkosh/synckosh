package com.debkosh.synckosh

import org.junit.AfterClass
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.BeforeClass
import org.junit.Test
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import java.nio.file.Files

/**
 * Devices syncing through a real Go server (js/test/server), and a Go device (js/test/device)
 * reading what a Kotlin device wrote and writing back.
 */
class SyncTest {
    companion object {
        private val repo = File(System.getProperty("synckosh.repo"))
        private val bin = Files.createTempDirectory("synckosh-kotlin-").toFile()
        private lateinit var server: Process
        lateinit var url: String

        @BeforeClass
        @JvmStatic
        fun start() {
            for (cmd in listOf("server", "device")) {
                val b = ProcessBuilder("go", "build", "-o", File(bin, cmd).path, "./js/test/$cmd").directory(repo).inheritIO().start()
                check(b.waitFor() == 0) { "go build $cmd" }
            }
            server = ProcessBuilder(File(bin, "server").path).redirectError(ProcessBuilder.Redirect.INHERIT).start()
            url = server.inputStream.bufferedReader().readLine() ?: error("the server didn't start")
        }

        @AfterClass
        @JvmStatic
        fun stop() {
            server.destroy()
            bin.deleteRecursively()
        }

        private var buckets = 0
        fun bucket() = "bucket${++buckets}-${System.currentTimeMillis()}"

        fun reset(token: String) {
            val c = URL("$url/test/reset?bucket=$token").openConnection() as HttpURLConnection
            c.requestMethod = "POST"
            assertEquals(200, c.responseCode)
            c.disconnect()
        }

        /** Runs the Go device: it joins, puts the items given, syncs and prints the live items of their collection. */
        fun goDevice(token: String, passphrase: String, items: String): List<Item> {
            val p = ProcessBuilder(File(bin, "device").path, "sync", url, token, passphrase).redirectError(ProcessBuilder.Redirect.INHERIT).start()
            p.outputStream.use { it.write(utf8(items)) }
            val out = p.inputStream.bufferedReader().readText()
            check(p.waitFor() == 0) { "device sync" }
            return (Json.parse(out) as Json.Arr).items.map(::fromWire)
        }
    }

    private val passphrase = "correct horse battery staple"

    private fun client(token: String) = Client(url, token)
    private fun device(token: String, key: DataKey?, cfg: (Config) -> Config = { it }) =
        Replica.open(cfg(Config(MemoryLocal(), client(token), key)))

    private fun text(it: Item) = ((Json.parse(it.private!!) as Json.Obj)["text"] as Json.Str).value
    private fun texts(r: Replica, collection: String) = r.items(collection).map(::text).sorted()
    private fun todo(text: String, pub: String? = null) = Item("todos", "todo", newGUID(), public = pub, private = """{"text":"$text"}""")

    @Test
    fun twoDevicesCreateJoinAndSeeEachOthersItemsSealed() {
        val token = bucket()
        val keyA = create(client(token), passphrase, "Main passphrase")
        assertThrows(HasKeyException::class.java) { create(client(token), passphrase, "again") }
        assertThrows(PassphraseException::class.java) { join(client(token), "wrong passphrase") }
        val keyB = join(client(token), passphrase)
        assertEquals(keyA.id, keyB.id)
        assertTrue(keyA.bytes().contentEquals(keyB.bytes()))

        val a = device(token, keyA)
        val b = device(token, keyB)
        val (milk) = a.put(todo("milk", """{"order":"V"}"""), todo("eggs"))
        assertEquals(setOf(LIBRARY_COLLECTION), a.sync()) // its own items change nothing it shows
        assertEquals(setOf(LIBRARY_COLLECTION, "todos"), b.sync())
        assertEquals(listOf("eggs", "milk"), texts(b, "todos"))
        assertEquals("""{"order":"V"}""", b.get("todos", milk.guid)!!.public)
        assertEquals(emptySet<String>(), b.sync())

        b.put(b.get("todos", milk.guid)!!.copy(private = """{"text":"oat milk"}"""))
        val eggs = b.items("todos").first { text(it) == "eggs" }
        b.delete("todos", eggs.guid)
        b.sync()
        assertEquals(setOf("todos"), a.sync())
        assertEquals(listOf("oat milk"), texts(a, "todos"))
        assertNull(a.get("todos", eggs.guid)) // removed once the server holds the delete

        // The server holds only sealed private parts.
        val raw = client(token).pull(Filter(), 0)
        assertTrue(raw.items.size >= 3)
        for (it in raw.items) assertEquals(setOf("box", "key"), (Json.parse(it.private!!) as Json.Obj).fields.keys - "public")
        assertFalse(raw.items.any { "milk" in it.toString() || "eggs" in it.toString() })
        // A pull can ask for some collections and datatypes only.
        val keys = client(token).pull(Filter(listOf(LIBRARY_COLLECTION), listOf(SEALED_KEY_DATATYPE)), 0)
        assertTrue(keys.items.isNotEmpty() && keys.items.all { it.collection == LIBRARY_COLLECTION && it.datatype == SEALED_KEY_DATATYPE })
        val todos = client(token).pull(Filter(listOf("todos", "notes"), listOf("todo")), 0)
        assertTrue(todos.items.size >= 2 && todos.items.all { it.collection == "todos" })
    }

    @Test
    fun itemsWrittenBeforeSyncIsOnArePushedWhenItIs() {
        val local = MemoryLocal()
        Replica.open(Config(local)).put(todo("before sync"))
        val token = bucket()
        val key = create(client(token), passphrase, "Main")
        Replica.open(Config(local, client(token), key)).sync()
        val b = device(token, join(client(token), passphrase))
        b.sync()
        assertEquals(listOf("before sync"), texts(b, "todos"))
        // A plain bucket from day one works the same.
        val plainToken = bucket()
        val plain = MemoryLocal()
        Replica.open(Config(plain)).put(todo("plain"))
        Replica.open(Config(plain, client(plainToken))).sync()
        assertEquals(BucketState.PLAIN, look(client(plainToken)))
        val c = device(plainToken, null)
        c.sync()
        assertEquals(listOf("plain"), texts(c, "todos"))
    }

    @Test
    fun aBackupCodeJoinsADeviceAndItsCopyCanBeRemovedAlone() {
        val token = bucket()
        val key = create(client(token), passphrase, "Main")
        val a = device(token, key)
        val (code, copy) = key.backupCode("Backup code")
        val (stored) = a.put(copy)
        a.sync()
        assertEquals(key.id, join(client(token), code).id)
        a.delete(LIBRARY_COLLECTION, stored.guid)
        a.sync()
        assertThrows(PassphraseException::class.java) { join(client(token), code) }
        assertEquals(key.id, join(client(token), passphrase).id)
    }

    private fun tags(it: Item) = ((Json.parse(it.private!!) as Json.Obj)["tags"] as Json.Arr).items.map { (it as Json.Str).value }

    @Test
    fun mergersJoinOfflineEditsWithoutOneTheNewestWins() {
        val token = bucket()
        val key = create(client(token), passphrase, "Main")
        val union = Merger { l, r ->
            val all = (tags(l) + tags(r)).toSortedSet().map { Json.Str(it) }
            l.copy(deleted = false, private = Json.obj("tags" to Json.Arr(all)).write())
        }
        val a = device(token, key) { it.copy(mergers = mapOf("tagset" to union)) }
        val b = device(token, key) { it.copy(mergers = mapOf("tagset" to union)) }
        val (set) = a.put(Item("notes", "tagset", newGUID(), private = """{"tags":["x"]}"""))
        val (note) = a.put(Item("notes", "note", newGUID(), private = """{"text":"one"}"""))
        a.sync()
        b.sync()
        a.put(set.copy(private = """{"tags":["x","a"]}"""), note.copy(private = """{"text":"from a"}"""))
        b.put(b.get("notes", set.guid)!!.copy(private = """{"tags":["x","b"]}"""))
        b.put(b.get("notes", note.guid)!!.copy(private = """{"text":"from b"}"""))
        a.sync()
        b.sync()
        a.sync()
        for (r in listOf(a, b)) {
            assertEquals(listOf("a", "b", "x"), tags(r.get("notes", set.guid)!!))
            assertEquals("from b", text(r.get("notes", note.guid)!!))
        }
    }

    @Test
    fun aDeleteBeforeReachesEveryDeviceAndPushesFillToTheLimits() {
        val token = bucket()
        val key = create(client(token), passphrase, "Main")
        val a = device(token, key) { it.copy(limits = Limits(pushItems = 2)) }
        val b = device(token, key)
        for (i in 0 until 5) a.put(Item("history", "visit", newGUID(), private = """{"text":"old$i"}"""))
        a.sync()
        b.sync()
        assertEquals(5, b.items("history").size)
        Thread.sleep(5)
        b.deleteBefore("history", System.currentTimeMillis())
        b.put(Item("history", "visit", newGUID(), private = """{"text":"new"}"""))
        b.sync()
        assertTrue("history" in a.sync())
        assertEquals(listOf("new"), texts(a, "history"))
        // The server forgot them too: a new device gets only the new one.
        val c = device(token, key)
        c.sync()
        assertEquals(listOf("new"), texts(c, "history"))
    }

    @Test
    fun afterTheServerLosesABucketTheDevicesPushEverythingBack() {
        val token = bucket()
        val key = create(client(token), passphrase, "Main")
        val a = device(token, key)
        a.put(todo("kept"))
        a.sync()
        reset(token)
        a.sync()
        val b = device(token, key)
        b.sync()
        assertEquals(listOf("kept"), texts(b, "todos"))
    }

    @Test
    fun lookAndADeviceThatHoldsTheKeyChecksChangesAndAddsPassphrases() {
        val token = bucket()
        val c = client(token)
        assertEquals(BucketState.NEW, look(c))
        val key = create(c, passphrase, "Main")
        assertEquals(BucketState.KEYED, look(c))
        val a = device(token, key)
        a.sync()
        a.checkPassphrase(passphrase)
        assertThrows(PassphraseException::class.java) { a.checkPassphrase("wrong") }
        val (code, made) = a.addBackupCode("Printed")
        assertTrue(made.backupCode && made.label == "Printed" && Math.abs(made.created - System.currentTimeMillis()) < 60_000)
        a.setPassphrase("a second passphrase", "Main")
        a.sync()
        assertEquals(listOf("Main" to false, "Printed" to true), a.passphrases().map { it.label to it.backupCode }.sortedBy { it.first })
        assertThrows(PassphraseException::class.java) { join(c, passphrase) }
        for (p in listOf("a second passphrase", code)) assertEquals(key.id, join(c, p).id)
        val plain = device(bucket(), null)
        plain.put(todo("plain"))
        plain.sync()
        assertThrows(NoKeyException::class.java) { plain.checkPassphrase("x") }
    }

    @Test
    fun aForgottenPassphraseJoinWithTheCodeAsTypedSetANewOneAndSwapTheCode() {
        val token = bucket()
        val c = client(token)
        val key = create(c, "forgotten", "Main")
        val a = device(token, key)
        a.sync()
        val (code, first) = a.addBackupCode("Backup, 22 Nov")
        a.checkPassphrase(code)
        a.sync()
        val typed = code.lowercase().replace("-", "").replace('0', 'o').replace('1', 'l')
        val k = join(c, typed)
        assertEquals(key.id, k.id)
        val b = device(token, k)
        b.sync()
        b.setPassphrase("remembered", "Main")
        val (_, second) = b.addBackupCode("Backup, 23 Nov")
        b.removePassphrase(first.guid)
        assertThrows(NoCopyException::class.java) { b.removePassphrase(first.guid) }
        b.sync()
        a.sync()
        val ps = a.passphrases()
        assertEquals(
            listOf(Triple("Backup, 23 Nov", true, true), Triple("Main", false, false)),
            ps.map { Triple(it.label, it.backupCode, it.guid == second.guid) }.sortedBy { it.first },
        )
        assertTrue(ps.all { it.created > 0 })
        assertThrows(PassphraseException::class.java) { join(c, code) }
        assertEquals(key.id, join(c, "remembered").id)
    }

    @Test
    fun aBucketWithNoCopyOfTheKeyLeftIsResetTheDeviceStopsAndPushesNothing() {
        val token = bucket()
        val key = create(client(token), passphrase, "Main")
        val a = device(token, key)
        a.sync()
        for (copy in a.items(LIBRARY_COLLECTION)) a.delete(LIBRARY_COLLECTION, copy.guid)
        a.put(todo("mine"))
        a.sync()
        val before = client(token).pull(Filter(), 0).items.size
        reset(token)
        a.put(todo("after"))
        repeat(2) { assertThrows(BucketResetException::class.java) { a.sync() } }
        assertEquals(before, client(token).pull(Filter(), 0).items.size)
    }

    @Test
    fun itemsUnderAnotherKeyAreLockedForgedOnesRejected() {
        val token = bucket()
        val key = create(client(token), passphrase, "Main")
        val a = device(token, key)
        a.sync()
        val raw = client(token)
        val base = Item("todos", "todo", newGUID(), timestamp = System.currentTimeMillis())
        raw.push(listOf(DataKey.create().seal(base.copy(guid = newGUID(), private = """{"text":"other key"}"""))))
        val forged = key.seal(base.copy(guid = newGUID(), private = """{"text":"real"}"""))
        raw.push(listOf(forged.copy(timestamp = forged.timestamp + 1)))
        raw.push(listOf(base.copy(guid = newGUID(), private = """{"text":"plain"}""")))
        val e = assertThrows(RejectedException::class.java) { a.sync() }
        assertEquals(2, e.items.size)
        assertEquals(setOf("todos"), e.changed) // the locked one
        assertEquals(emptyList<String>(), texts(a, "todos"))
        assertEquals(1, a.locked("todos").size)
    }

    @Test
    fun theSameThingMadeOnTwoDevicesKotlinAndGoIsOneItem() {
        val token = bucket()
        val key = create(client(token), passphrase, "Main")
        val a = device(token, key)
        val b = device(token, key)
        val (milk) = a.put(Item("todos", "todo", newGUID(), private = """{"text":"milk","n":[1,2.5]}"""))
        b.put(Item("todos", "todo", newGUID(), private = """{"n":[1.0,2.50],"text":"milk"}"""))
        b.put(todo("eggs"))
        a.sync()
        b.sync() // b finds a's milk in its pull, and drops its own
        a.sync()
        for (r in listOf(a, b)) assertEquals(listOf("eggs", "milk"), texts(r, "todos"))
        assertEquals(milk.guid, b.items("todos").first { text(it) == "milk" }.guid)
        // A Go device that pulled before it made the same thing has it refused as identity-taken,
        // and takes the server's: its canonical JSON and identity are the Kotlin device's.
        val seen = goDevice(token, passphrase, """[{"guid":"${newGUID()}","collection":"todos","datatype":"todo","private":{"text":"eggs"}}]""")
        assertEquals(listOf("eggs", "milk"), seen.map(::text).sorted())
        a.sync()
        assertEquals(listOf("eggs", "milk"), texts(a, "todos"))
    }

    @Test
    fun aGoDeviceReadsWhatAKotlinDeviceWroteAndWritesBack() {
        val token = bucket()
        val key = create(client(token), passphrase, "Main")
        val a = device(token, key) { it.copy(sealPublic = setOf("todo")) }
        a.put(Item("todos", "todo", newGUID(), public = """{"order":"V","t":"a<b&c é"}""", private = """{"text":"from kotlin","n":[1,2.5]}"""))
        a.sync()
        val seen = goDevice(token, passphrase, """[{"guid":"${newGUID()}","collection":"todos","datatype":"todo","public":{"order":"W"},"private":{"text":"from go"}}]""")
        val k = seen.first { text(it) == "from kotlin" }
        assertEquals(canonical("""{"text":"from kotlin","n":[1,2.5]}"""), canonical(k.private!!))
        assertEquals(canonical("""{"order":"V","t":"a<b&c é"}"""), canonical(k.public!!))
        assertEquals(setOf("todos"), a.sync())
        assertEquals(listOf("from go", "from kotlin"), texts(a, "todos"))
    }
}
