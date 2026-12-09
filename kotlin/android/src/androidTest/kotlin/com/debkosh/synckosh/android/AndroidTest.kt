package com.debkosh.synckosh.android

import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.debkosh.synckosh.Client
import com.debkosh.synckosh.Config
import com.debkosh.synckosh.DataKey
import com.debkosh.synckosh.Entry
import com.debkosh.synckosh.Item
import com.debkosh.synckosh.Replica
import com.debkosh.synckosh.create
import com.debkosh.synckosh.join
import com.debkosh.synckosh.newGUID
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith

/**
 * SqliteLocal and KeystoreKey on a device. With the instrumentation argument `url`, the Go test
 * server's address as the device reaches it, a replica on SqliteLocal also syncs through it.
 */
@RunWith(AndroidJUnit4::class)
class AndroidTest {
    private val context = InstrumentationRegistry.getInstrumentation().targetContext

    private fun fresh(name: String): SqliteLocal {
        context.deleteDatabase(name)
        return SqliteLocal(context, name)
    }

    @Test
    fun sqliteLocalKeepsEntriesAndMeta() {
        val l = fresh("local-test.db")
        val a = Item("todos", "todo", "b", timestamp = 2, public = """{"order":"V"}""", private = """{"text":"milk"}""", sequence = 7)
        val b = Item("notes", "note", "a", timestamp = 3, deleted = true, base = 4, identity = "0".repeat(64), deletedAt = 9)
        l.put(listOf(Entry(a, pending = true, sent = 2), Entry(b, locked = true)))
        assertEquals(Entry(a, pending = true, sent = 2), l.get("todos", "b"))
        assertEquals(listOf("notes", "todos"), l.entries("").map { it.item.collection })
        assertEquals(listOf(Entry(b, locked = true)), l.entries("notes"))
        assertEquals(listOf("b"), l.pending().map { it.item.guid })
        l.put(listOf(Entry(a.copy(private = """{"text":"oat milk"}"""))))
        assertEquals(emptyList<Entry>(), l.pending())
        l.remove("todos", listOf("b", "missing"))
        assertNull(l.get("todos", "b"))
        l.setMeta("after", "12")
        assertEquals("12", l.meta("after"))
        l.setMeta("after", null)
        assertNull(l.meta("after"))
        l.close()
        // A replica's edits outlast the process.
        val r = Replica.open(Config(fresh("replica-test.db")))
        val (put) = r.put(Item("todos", "todo", newGUID(), private = """{"text":"kept"}"""))
        val again = Replica.open(Config(SqliteLocal(context, "replica-test.db")))
        assertEquals(put, again.get("todos", put.guid))
    }

    @Test
    fun keystoreKeyKeepsTheDataKey() {
        val k = KeystoreKey(context, "test")
        k.clear()
        assertNull(k.load())
        val key = DataKey.create()
        k.save(key)
        val got = KeystoreKey(context, "test").load()!!
        assertEquals(key.id, got.id)
        assertArrayEquals(key.bytes(), got.bytes())
        val other = DataKey.create()
        k.save(other)
        assertEquals(other.id, k.load()!!.id)
        assertNull(KeystoreKey(context, "another").load())
        k.clear()
        assertNull(k.load())
    }

    @Test
    fun aReplicaOnSqliteSyncsThroughTheServer() {
        val url = InstrumentationRegistry.getArguments().getString("url")
        assumeTrue("no url argument: the sync test needs the Go test server", url != null)
        val token = "android-${System.currentTimeMillis()}"
        val c = Client(url!!, token)
        val key = create(c, "correct horse battery staple", "Main")
        val keys = KeystoreKey(context, "sync-test")
        keys.save(key)
        val a = Replica.open(Config(fresh("sync-a.db"), c, keys.load()))
        a.put(Item("todos", "todo", newGUID(), private = """{"text":"from android"}"""))
        a.sync()
        val b = Replica.open(Config(fresh("sync-b.db"), c, join(c, "correct horse battery staple")))
        assertEquals(setOf("_synckosh", "todos"), b.sync())
        assertEquals(listOf("""{"text":"from android"}"""), b.items("todos").map { it.private })
        keys.clear()
    }
}
