package com.debkosh.synckosh

/**
 * Merger joins two versions of one item that never saw each other: one edited here, or held
 * here, and one from the server. It gets no common ancestor, so it is only right for data that
 * can be joined without one: fields that carry their own clocks, or sets that only grow. It must
 * be a pure function, and should give the same content whichever version is local. Only
 * `deleted`, `public` and `private` of the result are used.
 */
public fun interface Merger {
    public fun merge(local: Item, remote: Item): Item
}

/** LockedException: the item is sealed under a key this device doesn't hold, so it can't be read or changed here. */
public class LockedException(what: String, public val item: Item? = null) :
    SynckoshException("$what: sealed with a key this device doesn't have")

/**
 * BucketResetException is sync's answer when the server has a new store id and the bucket holds
 * no sealed copy of this device's key: it was reset, or set up again under another key. The
 * device pushes nothing and keeps its old store id, so every sync throws the same, until the app
 * sets sync up again on this device.
 */
public class BucketResetException : SynckoshException("the bucket was reset: set sync up again on this device")

/** NoKeyException: the passphrase calls need a replica opened with a key. */
public class NoKeyException : SynckoshException("this device syncs without a key")

/** NoCopyException: removePassphrase's answer for a guid that isn't a live copy of this device's key. */
public class NoCopyException : SynckoshException("no such passphrase or backup code")

/** NoServerException: sync needs a replica opened with a client. */
public class NoServerException : SynckoshException("this replica has no server: open it with a client to sync")

/** HasKeyException is create's answer for a bucket that already holds items: join it with a passphrase. */
public class HasKeyException : SynckoshException("the bucket already holds items: join it with a passphrase")

/**
 * Passphrase is one of the bucket's sealed copies of this device's key: a passphrase's, or a
 * backup code's. Its label, kind and creation time are in the clear, so the server can show them
 * too; only the passphrase and the key are not.
 */
public data class Passphrase(
    val guid: String,
    val label: String,
    val backupCode: Boolean,
    /** In Unix milliseconds; 0 for a copy that doesn't say. */
    val created: Long,
)

private fun passphraseOf(it: Item): Passphrase {
    val c = readCopy(it)
    return Passphrase(it.guid, c.label, c.backupCode, c.created)
}

/** What a bucket holds, for a device about to set sync up. */
public enum class BucketState {
    /** Holds no item at all: create makes its key. */
    NEW,

    /** Holds a live sealed copy of a key: join opens it with a passphrase. */
    KEYED,

    /** Holds items and no live sealed copy: its devices sync without a key, or every copy was removed. */
    PLAIN,
}

private val copiesFilter = Filter(listOf(LIBRARY_COLLECTION), listOf(SEALED_KEY_DATATYPE))

/** look tells what a bucket holds, without a key or a passphrase. */
public fun look(c: Client): BucketState {
    if (c.pull(Filter(), 0).items.isEmpty()) return BucketState.NEW
    var after = 0L
    while (true) {
        val p = c.pull(copiesFilter, after)
        for (it in p.items) {
            if (it.deleted) continue
            if (runCatching { valid(it) }.isSuccess) return BucketState.KEYED
        }
        if (!p.more) return BucketState.PLAIN
        after = p.next
    }
}

/** Refused is a pushed item the server refused. It stays pending, and goes out again on the next sync. */
public data class Refused(
    val collection: String,
    val guid: String,
    /** One of REFUSED_... */
    val code: String,
    val error: String,
)

/**
 * RefusedException is what sync throws when the server refused some items. Everything else was
 * synced, and `changed` says which collections that changed. When the code is
 * REFUSED_TIMESTAMP_AHEAD, this device's clock is wrong, by `aheadMs`.
 */
public class RefusedException(public val items: List<Refused>, public val aheadMs: Long, public val changed: Set<String>) :
    SynckoshException(
        if (items.any { it.code == REFUSED_TIMESTAMP_AHEAD }) {
            "sync: the server refused ${items.size} items: this device's clock is ${Math.round(aheadMs / 60000.0)} minutes ahead of the server's"
        } else {
            "sync: the server refused ${items.size} items: ${items[0].collection} ${items[0].guid}: ${items[0].error}"
        },
    )

/** Rejected is an item from the server that this device didn't take: invalid, not sealed, or changed after it was sealed. */
public data class Rejected(val collection: String, val guid: String, val error: String)

/**
 * RejectedException is what sync throws when it rejected items from the server. Everything else
 * was synced, and `changed` says which collections that changed.
 */
public class RejectedException(public val items: List<Rejected>, public val changed: Set<String>) :
    SynckoshException("sync: rejected ${items.size} items from the server: ${items[0].collection} ${items[0].guid}: ${items[0].error}")

/** What a Replica needs. It syncs every collection: one the app or another device starts using needs no setup. */
public data class Config(
    val local: Local,
    /** The server; without one the replica keeps items here only, and sync throws NoServerException. */
    val client: Client? = null,
    /** Seals every item, and every item from the server must be sealed with it. Without a key everything is plain, and the server is trusted. */
    val key: DataKey? = null,
    /** The datatypes whose public part is sealed too, with a copy in the box, so the server can't change it. */
    val sealPublic: Set<String> = emptySet(),
    /**
     * Keeps deleted items here, with their data, until the app calls cleanup: items() hides them,
     * get() reports them deleted, and putting one again restores it.
     */
    val keepDeleted: Boolean = false,
    /** Join concurrent versions, by datatype. A datatype with none keeps the newest. */
    val mergers: Map<String, Merger> = emptyMap(),
    /** This device's limits; zero fields take Limits.DEFAULT. */
    val limits: Limits = Limits(),
    /**
     * What makes an item one thing with another: two live items of a collection with the same are
     * one, so two devices that each made it end with one item. The device hashes it, under a key
     * made from the data key, into the item's identity, which the server indexes and never reads
     * more of. Null from it means the item is one thing with no other. Without it, what makes two
     * items one is holding the same public and private parts, sameContent.
     */
    val identity: ((Item) -> ByteArray?)? = null,
)

/** Invalid is one item of a put that can't be stored: its place in the call, its names, and why. */
public data class Invalid(val index: Int, val collection: String, val guid: String, val reason: String, val error: Exception)

/** PutException is put's answer when some of its items can't be stored. It names every one, and none of the items were stored. */
public class PutException(public val items: List<Invalid>) : SynckoshException(
    "put: ${items.size} of the items can't be stored, so none were" +
        items.joinToString("") { "; item ${it.index} (${it.collection} ${it.guid}): ${it.reason}" },
)

private fun invalid(index: Int, it: Item, e: Exception) = Invalid(index, it.collection, it.guid, e.message ?: e.toString(), e)

/** Bounds the pull and push rounds of one sync. A round repeats only when the server changed its store id. */
private const val MAX_ROUNDS = 5

/** What one round of a sync couldn't sync. */
private class Report {
    val refused = ArrayList<Refused>()
    var ahead = 0L
    val rejected = ArrayList<Rejected>()

    fun reject(it: Item, err: Exception) {
        rejected.add(Rejected(it.collection, it.guid, err.message ?: err.toString()))
    }

    /** The exception for what didn't sync, the other one suppressed in it when both, or null. */
    fun error(changed: Set<String>): SynckoshException? {
        val errs = ArrayList<SynckoshException>()
        if (refused.isNotEmpty()) errs.add(RefusedException(refused, ahead, changed))
        if (rejected.isNotEmpty()) errs.add(RejectedException(rejected, changed))
        val first = errs.firstOrNull() ?: return null
        for (e in errs.drop(1)) first.addSuppressed(e)
        return first
    }
}

/** What one page, or one push's answer, does to this device's entries, stored together. */
private class Changes {
    val put = ArrayList<Entry>()
    val gone = LinkedHashMap<String, MutableList<String>>()

    fun remove(it: Item) {
        gone.getOrPut(it.collection) { ArrayList() }.add(it.guid)
    }
}

private fun what(collection: String, guid: String) = "$collection $guid"

/**
 * Replica is one device's copy of a bucket. Its calls block, so make them off the main thread;
 * they run one at a time, in the order called, from any thread.
 */
public class Replica private constructor(cfg: Config) {
    private val c = cfg.client
    private val local = cfg.local
    private val key = cfg.key
    private val sealPublic = cfg.sealPublic
    private val keepDeleted = cfg.keepDeleted
    private val mergers = cfg.mergers
    private val identityOf = cfg.identity
    private var limits = cfg.limits.orDefaults()
    private val clock = Clock()
    private val lock = Any()

    /** During a sync: by collection and identity, this device's items the server can't hold yet. */
    private var fresh: MutableMap<String, String>? = null

    /** During a sync: the collections whose items this device changed for what it took. */
    private val changed = sortedSetOf<String>()

    public companion object {
        /** open opens a device's replica, with its clock where it left off. */
        public fun open(config: Config): Replica {
            val r = Replica(config)
            val b = r.local.meta("clock")
            if (b != null) r.clock.observe(b.toLongOrNull() ?: throw SynckoshException("clock: $b"))
            return r
        }
    }

    private fun saveClock() = local.setMeta("clock", clock.last().toString())

    /** An item's identity, or none for a deleted one or one of the library's. */
    private fun identity(it: Item): String {
        if (it.deleted || it.collection == LIBRARY_COLLECTION) return ""
        val what = if (identityOf != null) identityOf.invoke(it) ?: return "" else sameContent(it)
        return identity(key, what)
    }

    /**
     * Whether the server's holder of an identity is one thing with an item of this device's: it
     * opens, it is live, and its own content gives the same identity. The identity the server says
     * it has is not trusted.
     */
    private fun sameThing(holder: Item, mine: Item): Boolean = try {
        valid(holder)
        val opened = open(holder)
        if (opened.deleted || opened.collection != mine.collection || opened.guid == mine.guid) {
            false
        } else {
            val id = identity(mine)
            id != "" && identity(opened) == id
        }
    } catch (e: Exception) {
        false
    }

    /** An item as it goes to the server, with its identity. */
    private fun seal(it: Item): Item {
        val out = it.copy(identity = identity(it))
        return key?.seal(out, it.datatype in sealPublic) ?: out
    }

    /** An item from the server as this device keeps it: throws UnknownKeyException for another key's, and otherwise for one changed or forged. */
    private fun open(it: Item): Item = key?.open(it) ?: it

    /**
     * put records edits made here, in one write. Every item names its guid: a new one takes one
     * from newGUID, and an edit keeps its item's. Timestamps are set here, and so is each item's
     * base; its deleted, sequence and deletedAt are ignored. It returns the items as stored. If
     * any item can't be stored, being invalid, too big to push once sealed, or locked, it throws a
     * PutException naming every such item, and stores none of them.
     */
    public fun put(items: List<Item>): List<Item> = synchronized(lock) {
        val out = ArrayList<Item>()
        val bad = ArrayList<Invalid>()
        items.forEachIndexed { i, given ->
            var it = given.copy(timestamp = 0, deleted = false, sequence = 0, deletedAt = 0)
            try {
                it = it.normalized()
                if (it.guid.isEmpty()) throw SynckoshException("no guid: every item names one, and a new one takes it from newGUID")
                if (isDeleteBefore(it)) throw SynckoshException("a delete-before is written with deleteBefore")
                if (local.get(it.collection, it.guid)?.locked == true) throw LockedException(what(it.collection, it.guid))
                // Checked here too, so one answer names every item.
                check(it.copy(timestamp = maxOf(clock.last(), 1)))
            } catch (e: Exception) {
                bad.add(invalid(i, it, e))
            }
            out.add(it)
        }
        if (bad.isNotEmpty()) throw PutException(bad)
        write(out)
    }

    /** put records edits made here, in one write; see put(List). */
    public fun put(vararg items: Item): List<Item> = put(items.toList())

    /**
     * delete marks an item deleted. The server keeps it, with its data, until its cleanup. This
     * device removes it once the server holds the delete, or with keepDeleted keeps it, so putting
     * it again restores it.
     */
    public fun delete(collection: String, guid: String): Unit = synchronized(lock) {
        val e = local.get(collection, guid)
        if (e == null || e.item.deleted) return
        if (e.locked) throw LockedException(what(collection, guid))
        write(listOf(e.item.copy(deleted = true, sequence = 0, deletedAt = 0)))
    }

    /**
     * deleteBefore deletes every item of a collection with a timestamp at or before `before`, in
     * Unix milliseconds, on every device, in one item: the collection's delete-before. The server
     * forgets those items at once, and stores none at or before the cutoff again. The cutoff only
     * moves forward.
     */
    public fun deleteBefore(collection: String, before: Long): Unit = synchronized(lock) {
        var cut = before
        if (cut > System.currentTimeMillis() + Clock.MAX_AHEAD) throw SynckoshException("delete before $cut: more than an hour ahead")
        if (!validName(collection) || collection == LIBRARY_COLLECTION) {
            throw SynckoshException("delete before: \"$collection\" is not an app's collection")
        }
        val guid = deleteBeforeGUID(collection)
        val old = local.get(LIBRARY_COLLECTION, guid)
        if (old?.locked == true) throw LockedException(what(LIBRARY_COLLECTION, guid))
        if (old != null) cut = maxOf(cut, runCatching { cutoff(old.item).before }.getOrDefault(0))
        val it = Item(LIBRARY_COLLECTION, DELETE_BEFORE_DATATYPE, guid, public = cutoffPart(collection, cut))
        write(listOf(it))
        cut(it)
    }

    /** Follows a delete-before this device wrote or took. */
    private fun cut(it: Item) {
        val c = cutoff(it)
        clock.observe(c.before)
        changed.add(c.collection)
        if (keepDeleted) return
        val gone = local.entries(c.collection).filter { it.item.timestamp <= c.before }.map { it.item.guid }
        local.remove(c.collection, gone)
    }

    /** A collection's delete-before cutoff, 0 if it has none this device can open. */
    private fun cutoffOf(collection: String): Long {
        if (collection == LIBRARY_COLLECTION) return 0
        val e = local.get(LIBRARY_COLLECTION, deleteBeforeGUID(collection))
        if (e == null || e.locked) return 0
        return cutoff(e.item).before
    }

    /**
     * Stores edits made here, all with one timestamp. Each edit's base is the sequence number of
     * the stored version it was made from; an edit of an edit not yet sent keeps that one's base,
     * and its sent, as the server may hold it already. It returns the items as stored.
     */
    private fun write(items: List<Item>): List<Item> {
        val ts = clock.now()
        val es = ArrayList<Entry>()
        val bad = ArrayList<Invalid>()
        items.forEachIndexed { i, given ->
            val old = local.get(given.collection, given.guid)
            var base = 0L
            var sent = 0L
            if (old?.pending == true) {
                base = old.item.base
                sent = old.sent
            } else if (old != null) {
                base = old.item.sequence
            }
            val it = given.copy(base = base, timestamp = ts)
            try {
                check(it)
            } catch (e: Exception) {
                bad.add(invalid(i, it, e))
            }
            es.add(Entry(it, pending = true, sent = sent))
        }
        if (bad.isNotEmpty()) throw PutException(bad)
        local.put(es)
        saveClock()
        return es.map { it.item }
    }

    /** Refuses an edit the server would refuse for good: an invalid name, or one over the item limit once sealed. */
    private fun check(it: Item) {
        valid(it)
        val n = wireSize(seal(it))
        if (n > limits.itemBytes) throw SynckoshException("$n bytes sealed, over the item limit of ${limits.itemBytes}")
    }

    /** The live sealed copies of this device's key that it holds. */
    private fun copies(): List<Item> {
        val k = key ?: throw NoKeyException()
        return local.entries(LIBRARY_COLLECTION)
            .filter { !it.locked && !it.item.deleted && it.item.datatype == SEALED_KEY_DATATYPE }
            .map { it.item }
            .filter { runCatching { readCopy(it).keyId == k.id }.getOrDefault(false) }
    }

    /** passphrases lists the bucket's passphrases and backup codes for this device's key, as of its last sync. */
    public fun passphrases(): List<Passphrase> = synchronized(lock) { copies().map(::passphraseOf) }

    /**
     * checkPassphrase returns if passphrase opens one of the bucket's copies of this device's key,
     * as of its last sync, and throws PassphraseException if none. It reads no network.
     */
    public fun checkPassphrase(passphrase: String): Unit = synchronized(lock) {
        for (it in copies()) if (key!!.unlocks(it, passphrase)) return
        throw PassphraseException()
    }

    /**
     * setPassphrase makes passphrase the bucket's passphrase, in one write: a new sealed copy, and
     * every other passphrase's copy of this device's key deleted. Backup codes stay. The data key
     * doesn't change, and the next sync sends the change.
     */
    public fun setPassphrase(passphrase: String, label: String): Unit = synchronized(lock) {
        val old = copies()
        val out = arrayListOf(key!!.sealedCopy(passphrase, label))
        for (it in old) {
            if (readCopy(it).backupCode) continue
            out.add(it.copy(deleted = true, sequence = 0, deletedAt = 0))
        }
        write(out)
    }

    /** A backup code, to show once, and its passphrase entry, to remove later with removePassphrase. */
    public data class NewBackupCode(val code: String, val passphrase: Passphrase)

    /**
     * addBackupCode makes a backup code with its own sealed copy, which the next sync sends. It
     * returns the code, to show once, and its copy, to remove later with removePassphrase. How many
     * codes a bucket has is the app's choice: one that keeps one at a time removes the others after
     * this.
     */
    public fun addBackupCode(label: String): NewBackupCode = synchronized(lock) {
        val k = key ?: throw NoKeyException()
        val b = k.backupCode(label)
        write(listOf(b.copy))
        NewBackupCode(b.code, passphraseOf(b.copy))
    }

    /**
     * removePassphrase deletes one sealed copy of this device's key, a passphrase's or a backup
     * code's, by its guid, and the next sync sends the delete. The data key doesn't change. It
     * removes the last one too: then no new device can join until one is added. It throws
     * NoCopyException for a guid that isn't one.
     */
    public fun removePassphrase(guid: String): Unit = synchronized(lock) {
        val it = copies().find { it.guid == guid } ?: throw NoCopyException()
        write(listOf(it.copy(deleted = true, sequence = 0, deletedAt = 0)))
    }

    /**
     * get returns an item, deleted or not, or null if this device has none. It throws a
     * LockedException, holding the item as it came, for one this device can't open. An item at or
     * before its collection's delete-before cutoff is reported deleted.
     */
    public fun get(collection: String, guid: String): Item? = synchronized(lock) {
        val e = local.get(collection, guid) ?: return null
        if (e.locked) throw LockedException(what(collection, guid), e.item)
        if (e.item.timestamp <= cutoffOf(collection)) e.item.copy(deleted = true) else e.item
    }

    /**
     * items returns a collection's live items, in guid order, which is the order they were made.
     * Deleted and locked items are left out, and so are items at or before the collection's
     * delete-before cutoff.
     */
    public fun items(collection: String): List<Item> = synchronized(lock) {
        val cut = cutoffOf(collection)
        local.entries(collection).filter { !it.locked && !it.item.deleted && it.item.timestamp > cut }.map { it.item }
    }

    /**
     * locked returns a collection's items sealed under a key this device doesn't hold, as they
     * came. Nothing in them is verified, so an app must not trust what they show.
     */
    public fun locked(collection: String): List<Item> = synchronized(lock) {
        local.entries(collection).filter { it.locked }.map { it.item }
    }

    /**
     * cleanup removes this device's entries deleted longer ago than ageMs: by when the server
     * stored the delete if this device knows it, else by the delete's timestamp; for items at or
     * before a delete-before cutoff, by when the delete-before was written. Pending entries stay.
     * It returns how many it removed.
     */
    public fun cleanup(ageMs: Long): Int = synchronized(lock) {
        val before = System.currentTimeMillis() - ageMs
        val all = local.entries("")
        val cuts = HashMap<String, Long>()
        for (e in all) {
            if (!e.locked && isDeleteBefore(e.item) && e.item.timestamp < before) {
                runCatching { cutoff(e.item) }.getOrNull()?.let { cuts[it.collection] = it.before }
            }
        }
        val gone = Changes()
        var n = 0
        for (e in all) {
            val it = e.item
            val deletedAt = if (it.deletedAt != 0L) it.deletedAt else it.timestamp
            if (!e.pending && !e.locked && !isDeleteBefore(it) &&
                ((it.deleted && deletedAt < before) || it.timestamp <= (cuts[it.collection] ?: 0))
            ) {
                gone.remove(it)
                n++
            }
        }
        for ((collection, guids) in gone.gone) local.remove(collection, guids)
        n
    }

    /**
     * sync pulls what is new, then pushes what changed here, and returns the collections whose
     * items it changed on this device for what it took from the server: the ones an app shows
     * again. LIBRARY_COLLECTION among them means the passphrases may have changed. If the
     * server's store id has changed since this device last synced, the server may have lost data,
     * so the device pushes all it has. If the server refused some items, sync syncs the rest and
     * throws a RefusedException; if it rejected items from the server, a RejectedException; when
     * both, the RefusedException with the other suppressed in it. Both carry what changed too.
     */
    public fun sync(): Set<String> = synchronized(lock) {
        val c = c ?: throw NoServerException()
        changed.clear()
        try {
            for (round in 0 until MAX_ROUNDS) {
                val rp = Report()
                findFresh()
                val again = pull(c, rp)
                val restart = push(c, rp)
                saveClock()
                if (!again && !restart) {
                    val out = changed.toSet()
                    rp.error(out)?.let { throw it }
                    return out
                }
            }
            throw SynckoshException("sync: not settled after $MAX_ROUNDS rounds")
        } finally {
            fresh = null
            changed.clear()
        }
    }

    /**
     * Notes, by collection and identity, this device's items the server can't hold yet: pending,
     * never stored and never sent. One the pull brings under another guid is the same thing, made
     * on two devices, and this device takes the server's.
     */
    private fun findFresh() {
        fresh = null
        for (e in local.pending()) {
            val it = e.item
            if (e.locked || it.deleted || it.base != 0L || it.sequence != 0L || e.sent != 0L) continue
            val id = identity(it)
            if (id.isEmpty()) continue
            val f = fresh ?: HashMap<String, String>()
            f[it.collection + "\u0000" + id] = it.guid
            fresh = f
        }
    }

    /**
     * Compares the server's store id with the one this device last synced with. On a new one, the
     * server may have lost data. If the bucket still holds a sealed copy of this device's key, as
     * after a restore from a backup, the device refills it; if none, the bucket was reset, and it
     * throws BucketResetException. A device without a key refills. The store id is saved last: a
     * crash before repeats the refill.
     */
    private fun checkStore(c: Client, id: String): Boolean {
        val old = local.meta("store")
        if (old == id) return false
        if (old != null) {
            if (key != null && !keyHeld(c)) throw BucketResetException()
            refill()
        }
        local.setMeta("store", id)
        return old != null
    }

    /** Whether the bucket holds a live sealed copy of this device's key: one that opens under it. */
    private fun keyHeld(c: Client): Boolean {
        var after = 0L
        while (true) {
            val p = c.pull(copiesFilter, after, limits.pageBytes)
            for (it in p.items) {
                if (it.deleted) continue
                try {
                    valid(it)
                    key!!.open(it)
                    return true
                } catch (e: Exception) {
                    // not a copy of this device's key
                }
            }
            if (!p.more) return false
            after = p.next
        }
    }

    /** Marks every entry this device can open pending, to push it all back, and reads from the start. */
    private fun refill() {
        local.put(local.entries("").map { e ->
            Entry(e.item.copy(sequence = 0, base = 0), pending = e.pending || !e.locked, locked = e.locked)
        })
        setCursor(0)
        local.setMeta("pulled", null)
    }

    /** The cursor is the sequence number of the last item this device has from the server. */
    private fun cursor(): Long = local.meta("after")?.toLong() ?: 0

    private fun setCursor(n: Long) = local.setMeta("after", n.toString())

    /** Stores an entry, or removes it if it is deleted and this device doesn't keep deletes. */
    private fun keep(ch: Changes, e: Entry) {
        if (e.item.deleted && !e.pending && !e.locked && !keepDeleted) ch.remove(e.item) else ch.put.add(e)
    }

    /** Stores an entry taken from the server, which changes what the app shows. */
    private fun taken(ch: Changes, e: Entry) {
        changed.add(e.item.collection)
        keep(ch, e)
    }

    private fun apply(ch: Changes) {
        local.put(ch.put)
        for ((collection, guids) in ch.gone) local.remove(collection, guids)
        for (e in ch.put) if (!e.locked && isDeleteBefore(e.item)) cut(e.item)
    }

    private fun pull(c: Client, rp: Report): Boolean {
        var restart = false
        var after = cursor()
        while (true) {
            val p = c.pull(Filter(), after, limits.pageBytes)
            if (checkStore(c, p.store)) {
                restart = true
                after = 0
                continue
            }
            if (stale(p)) {
                startOver()
                after = 0
                continue
            }
            val ch = Changes()
            for (it in p.items) take(it, rp, ch)
            apply(ch)
            after = p.next
            setCursor(after)
            if (!p.more) {
                local.setMeta("pulled", p.time.toString())
                return restart
            }
        }
    }

    /** Whether this device last finished a pull longer ago than the server keeps deleted items. */
    private fun stale(p: Page): Boolean {
        val b = local.meta("pulled") ?: return false
        if (p.cleanup <= 0) return false
        val pulled = b.toLongOrNull() ?: throw SynckoshException("pulled: $b")
        return p.time - pulled > p.cleanup
    }

    /** Makes a stale device a new one, but for its edits not yet sent. */
    private fun startOver() {
        val gone = Changes()
        for (e in local.entries("")) if (!e.pending) gone.remove(e.item)
        for ((collection, guids) in gone.gone) {
            local.remove(collection, guids)
            changed.add(collection)
        }
        setCursor(0)
        local.setMeta("pulled", null)
    }

    /**
     * Decides what an item from the server does here: it is taken, unless this device has a
     * version with a later timestamp. One sealed under a key this device doesn't hold is locked:
     * kept only where this device holds nothing it can open, or an older locked version. One that
     * is invalid, not sealed, or changed after it was sealed is rejected.
     */
    private fun take(remote: Item, rp: Report, ch: Changes) {
        try {
            valid(remote)
        } catch (e: Exception) {
            rp.reject(remote, e)
            return
        }
        var got: Item? = null
        try {
            got = open(remote)
            valid(got) // a delete-before's cutoff, from the box
        } catch (e: UnknownKeyException) {
            got = null
        } catch (e: Exception) {
            rp.reject(remote, e)
            return
        }
        val e = local.get(remote.collection, remote.guid)
        if (got == null) {
            if (e == null || (e.locked && e.item.timestamp <= remote.timestamp)) {
                changed.add(remote.collection)
                ch.put.add(Entry(remote, locked = true))
            }
            return
        }
        clock.observe(got.timestamp)
        val f = fresh
        if (e == null && f != null && !got.deleted) {
            val k = got.collection + "\u0000" + identity(got)
            val mine = f[k]
            if (mine != null && mine != got.guid) {
                // The same thing as an item made here and not yet sent: the server's wins, and this
                // device's, never stored anywhere, goes.
                f.remove(k)
                ch.remove(got.copy(guid = mine))
            }
        }
        if (e == null || e.locked) {
            taken(ch, Entry(got))
            return
        }
        if (e.sent != 0L && got.timestamp == e.sent) {
            // This device's own push, whose answer was lost: they have met.
            if (e.item.timestamp == e.sent) {
                keep(ch, Entry(got))
            } else {
                // edited again since
                ch.put.add(e.copy(item = e.item.copy(base = got.sequence), sent = 0))
            }
            return
        }
        val merge = mergers[got.datatype]
        if (merge != null && neverMet(e, got) && e.item.datatype == got.datatype) {
            val m = merge.merge(e.item, got).normalized()
            if (sameContent(e.item, got) || sameContent(m, got)) {
                taken(ch, Entry(got))
                return
            }
            // A new edit, after the remote one and made from it.
            val it = got.copy(
                deleted = m.deleted, public = m.public, private = m.private, timestamp = clock.now(),
                base = got.sequence, sequence = 0, deletedAt = 0,
            )
            changed.add(it.collection)
            ch.put.add(Entry(it, pending = true))
            return
        }
        if (e.item.timestamp > got.timestamp) return // this device's version is later, and is pushed
        taken(ch, Entry(got))
    }

    /**
     * Sends what changed here, as many items at a time as the limits allow. When a push's
     * sequence numbers follow straight on from the cursor, nothing else reached the server in
     * between, so the cursor moves past them and this device doesn't pull its own items back.
     */
    private fun push(c: Client, rp: Report): Boolean {
        var pending = local.pending().sortedBy { it.item.timestamp }
        var cur = cursor()
        while (pending.isNotEmpty()) {
            val out = ArrayList<Item>()
            var size = "{\"items\":[]}".length.toLong()
            while (out.size < pending.size && out.size < limits.pushItems) {
                val sealed = seal(pending[out.size].item)
                val n = wireSize(sealed)
                if (out.isNotEmpty() && size + n + 1 > limits.pushBytes) break
                size += n + 1
                out.add(sealed)
            }
            val batch = pending.subList(0, out.size).map { it.copy(sent = it.item.timestamp) }
            local.put(batch)
            val res = try {
                c.push(out)
            } catch (e: TooLargeException) {
                if (fit(e.limits)) continue // split to fit, and carry on
                throw e
            }
            pending = pending.subList(out.size, pending.size)
            if (checkStore(c, res.store)) return true
            val ch = Changes()
            var lo = 0L
            var hi = 0L
            res.results.forEachIndexed { i, rs ->
                if (rs.ok) {
                    // Stored, or, with no sequence number, at or before the collection's delete-before
                    // cutoff, which the server doesn't store again.
                    val e = batch[i]
                    keep(ch, Entry(e.item.copy(sequence = rs.sequence), locked = e.locked))
                    if (rs.sequence == 0L) return@forEachIndexed
                    if (lo == 0L || rs.sequence < lo) lo = rs.sequence
                    hi = maxOf(hi, rs.sequence)
                } else if (rs.code == REFUSED_IDENTITY_TAKEN && rs.current != null) {
                    // The server holds this thing already, under another guid: this device takes the
                    // server's and drops its own, which was never stored anywhere.
                    val mine = batch[i].item
                    if (!sameThing(rs.current, mine)) {
                        rp.refused.add(Refused(mine.collection, mine.guid, rs.code, "the server named as holder an item that isn't the same thing"))
                        return@forEachIndexed
                    }
                    take(rs.current, rp, ch)
                    ch.remove(mine)
                    changed.add(mine.collection)
                } else if (rs.current != null) {
                    // The server holds a later version: it wins, here too.
                    take(rs.current, rp, ch)
                } else {
                    val it = batch[i].item
                    rp.refused.add(Refused(it.collection, it.guid, rs.code, rs.error))
                    if (rs.code == REFUSED_TIMESTAMP_AHEAD) {
                        // Never stored anywhere, so it can take a new timestamp.
                        rp.ahead = maxOf(rp.ahead, it.timestamp - res.time)
                        clock.reset(res.time)
                        ch.put.add(batch[i].copy(item = it.copy(timestamp = clock.now()), sent = 0))
                    }
                }
            }
            apply(ch)
            if (lo == cur + 1) {
                cur = hi
                setCursor(cur)
            }
        }
        return false
    }

    /** Lowers this device's push limits to the server's, and says whether that changed them. */
    private fun fit(server: Limits): Boolean {
        val l = limits.copy(
            pushItems = if (server.pushItems > 0) minOf(limits.pushItems, server.pushItems) else limits.pushItems,
            pushBytes = if (server.pushBytes > 0) minOf(limits.pushBytes, server.pushBytes) else limits.pushBytes,
        )
        val moved = l != limits
        limits = l
        return moved
    }
}

/**
 * Whether a version from the server was made without seeing the one held here: the held one is
 * an edit not yet sent, made from a version before the remote one; or it is stored, and the
 * remote one, newer, was made from a version before it.
 */
private fun neverMet(local: Entry, remote: Item): Boolean {
    val rs = remote.sequence
    if (local.pending) return local.item.base != 0L && rs > local.item.base
    val ls = local.item.sequence
    return ls != 0L && rs > ls && remote.timestamp >= local.item.timestamp && remote.base != 0L && remote.base < ls
}

/** Whether two versions hold the same: then a merge makes no new edit. */
private fun sameContent(a: Item, b: Item): Boolean =
    a.deleted == b.deleted && json(a.public) == json(b.public) && json(a.private) == json(b.private)

/**
 * join returns a bucket's data key, opened with one of its passphrases, for the device to keep
 * in its own key store. It reads the bucket's sealed copies and takes the first that opens and
 * whose own seal checks out under the key it holds. It throws PassphraseException if none opens.
 * It runs Argon2id over 64 MiB for each copy it tries, so call it off the main thread.
 */
public fun join(c: Client, passphrase: String): DataKey {
    var after = 0L
    while (true) {
        val p = c.pull(copiesFilter, after)
        for (it in p.items) {
            if (it.deleted || it.datatype != SEALED_KEY_DATATYPE) continue
            try {
                valid(it)
                return openSealedCopy(it, passphrase)
            } catch (e: Exception) {
                // not this one
            }
        }
        if (!p.more) throw PassphraseException()
        after = p.next
    }
}

/**
 * create makes the data key of a new bucket and pushes its first sealed copy, under passphrase,
 * returning the key for the device to keep in its own key store. It throws HasKeyException if
 * the bucket holds any item at all, so two first runs don't make two keys.
 */
public fun create(c: Client, passphrase: String, label: String): DataKey {
    if (c.pull(Filter(), 0).items.isNotEmpty()) throw HasKeyException()
    val key = DataKey.create()
    val copy = key.sealedCopy(passphrase, label).copy(timestamp = System.currentTimeMillis())
    val rs = c.push(listOf(key.seal(copy, true))).results[0]
    if (!rs.ok) throw SynckoshException("create: the server didn't store the sealed copy: ${rs.code} ${rs.error}")
    return key
}
