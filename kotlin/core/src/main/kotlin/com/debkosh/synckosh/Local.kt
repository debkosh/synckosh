package com.debkosh.synckosh

/**
 * Entry is an item as a device keeps it: opened, and marked pending until the server has it. A
 * locked entry is one sealed under a key this device doesn't hold, kept as it came. `sent` is
 * the timestamp the entry was last pushed with, 0 for none, until the device sees the server's
 * answer: a version with that timestamp is this device's own push, even when the answer was lost.
 */
public data class Entry(
    val item: Item,
    val pending: Boolean = false,
    val locked: Boolean = false,
    val sent: Long = 0,
)

/**
 * Local is a device's own store. It is the real copy of the data: if the server loses anything,
 * devices push it back from here. MemoryLocal is one; on Android, SqliteLocal in
 * synckosh-android. A replica calls it from one thread at a time.
 */
public interface Local {
    public fun get(collection: String, guid: String): Entry?

    /** Stores entries, each replacing its collection and guid's, all together. */
    public fun put(entries: List<Entry>)

    public fun remove(collection: String, guids: List<String>)

    /** The entries of a collection, or of every collection if collection is empty, by collection then guid. */
    public fun entries(collection: String): List<Entry>

    /** The entries of every collection that the server doesn't have yet. */
    public fun pending(): List<Entry>

    /** A value the replica keeps, null if unset. */
    public fun meta(key: String): String?

    /** Sets a value, or clears it with null. */
    public fun setMeta(key: String, value: String?)
}

/** MemoryLocal is a Local in memory, for tests and for apps that keep their data elsewhere. */
public class MemoryLocal : Local {
    private val items = sortedMapOf<String, java.util.TreeMap<String, Entry>>()
    private val meta = HashMap<String, String>()

    @Synchronized
    override fun get(collection: String, guid: String): Entry? = items[collection]?.get(guid)

    @Synchronized
    override fun put(entries: List<Entry>) {
        for (e in entries) items.getOrPut(e.item.collection) { java.util.TreeMap() }[e.item.guid] = e
    }

    @Synchronized
    override fun remove(collection: String, guids: List<String>) {
        val c = items[collection] ?: return
        for (g in guids) c.remove(g)
    }

    @Synchronized
    override fun entries(collection: String): List<Entry> =
        if (collection.isEmpty()) items.values.flatMap { it.values } else items[collection]?.values?.toList() ?: emptyList()

    @Synchronized
    override fun pending(): List<Entry> = entries("").filter { it.pending }

    @Synchronized
    override fun meta(key: String): String? = meta[key]

    @Synchronized
    override fun setMeta(key: String, value: String?) {
        if (value == null) meta.remove(key) else meta[key] = value
    }
}
