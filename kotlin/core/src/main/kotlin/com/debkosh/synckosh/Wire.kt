package com.debkosh.synckosh

// What a server answers, the same for both ends.

/**
 * Result is the server's answer for one pushed item: stored with its sequence number, or not
 * stored because the server holds a version with a later timestamp, returned in `current`, or
 * refused with a `code` (one of REFUSED_...) and an `error` to read.
 */
public data class Result(
    val ok: Boolean,
    val sequence: Long = 0,
    val current: Item? = null,
    val code: String = "",
    val error: String = "",
)

/** Pushed is the server's answer to a push: one result per item, in the order sent. */
public data class Pushed(
    val store: String,
    /** The server's clock, in milliseconds. */
    val time: Long,
    val results: List<Result>,
)

/**
 * Page is one page of a pull. `time` is the server's clock, and `cleanup` the age after which it
 * removes deleted items, both in milliseconds; `cleanup` is 0 if it never does.
 */
public data class Page(
    val store: String,
    val items: List<Item>,
    val next: Long,
    val more: Boolean,
    val time: Long,
    val cleanup: Long,
)

/** The item's timestamp is more than MAX_AHEAD ahead of the server's clock: the device's clock is wrong. */
public const val REFUSED_TIMESTAMP_AHEAD: String = "timestamp-ahead"

/** The item is over the server's item limit. */
public const val REFUSED_TOO_BIG: String = "too-big"

/** A field is malformed, such as a collection name with capitals. */
public const val REFUSED_INVALID: String = "invalid"

/**
 * The item is new to the server, and a live item of its collection has its identity. The result's
 * `current` is that item, which the device checks and takes.
 */
public const val REFUSED_IDENTITY_TAKEN: String = "identity-taken"

/**
 * Limits bound what one request carries. The server and each device set their own; a zero field
 * means the default in Limits.DEFAULT.
 */
public data class Limits(
    /** One item as JSON on the wire, sealed. */
    val itemBytes: Int = 0,
    /** Items in one push. */
    val pushItems: Int = 0,
    /** One push request's body. */
    val pushBytes: Int = 0,
    /** The items of one pull page, but always at least one item. */
    val pageBytes: Int = 0,
) {
    /** The limits with every zero field set to its default. */
    public fun orDefaults(): Limits = Limits(
        itemBytes = if (itemBytes > 0) itemBytes else DEFAULT.itemBytes,
        pushItems = if (pushItems > 0) pushItems else DEFAULT.pushItems,
        pushBytes = if (pushBytes > 0) pushBytes else DEFAULT.pushBytes,
        pageBytes = if (pageBytes > 0) pageBytes else DEFAULT.pageBytes,
    )

    public companion object {
        /** The limits a side uses unless it sets its own. */
        public val DEFAULT: Limits = Limits(itemBytes = 1 shl 20, pushItems = 1000, pushBytes = 16 shl 20, pageBytes = 16 shl 20)
    }
}

/**
 * The one name the protocol keeps for itself: the collection of the library's own items. It holds
 * the data key's sealed copies, of datatype SEALED_KEY_DATATYPE, and each collection's
 * delete-before, of datatype DELETE_BEFORE_DATATYPE, and nothing else. An app's collections are
 * its own, and so is every datatype outside this collection.
 */
public const val LIBRARY_COLLECTION: String = "_synckosh"

/** The datatype of a sealed copy of the data key. */
public const val SEALED_KEY_DATATYPE: String = "sealedkey"

/** The datatype of a collection's delete-before. */
public const val DELETE_BEFORE_DATATYPE: String = "deletebefore"

/** deleteBeforeGUID is the guid of a collection's delete-before, the same on every device, so a collection has one. */
public fun deleteBeforeGUID(collection: String): String = "deletebefore:$collection"

private val nameRe = Regex("^[a-z0-9][a-z0-9._-]{0,63}$")
private val guidRe = Regex("^[A-Za-z0-9._:~-]{1,128}$")
private val identityRe = Regex("^[0-9a-f]{64}$")

/**
 * valid checks an item's names and timestamp, and for the library's own items what the protocol
 * reads in them. It throws IllegalArgumentException for an invalid one. The server refuses an
 * invalid item, a device won't put one, and a device takes none from the server.
 */
public fun valid(it: Item) {
    val lib = it.collection == LIBRARY_COLLECTION
    require(lib || nameRe.matches(it.collection)) {
        "collection: lowercase letters, digits, dot, dash or underscore, up to 64, starting with a letter or digit"
    }
    require(nameRe.matches(it.datatype)) {
        "datatype: lowercase letters, digits, dot, dash or underscore, up to 64, starting with a letter or digit"
    }
    require(guidRe.matches(it.guid)) { "guid: letters, digits and ._:~- up to 128" }
    require(it.timestamp > 0) { "timestamp: the time of the edit, in milliseconds" }
    require(it.identity.isEmpty() || identityRe.matches(it.identity)) { "identity: 64 lowercase hex digits, a SHA-256" }
    if (!lib || it.datatype == SEALED_KEY_DATATYPE) return
    require(it.datatype == DELETE_BEFORE_DATATYPE) {
        "the $LIBRARY_COLLECTION collection holds only $SEALED_KEY_DATATYPE and $DELETE_BEFORE_DATATYPE items"
    }
    val c = cutoff(it)
    require(it.guid == deleteBeforeGUID(c.collection)) { "a delete-before's guid is deleteBeforeGUID of its collection" }
    require(!it.deleted) { "a delete-before is never deleted" }
}

/** isDeleteBefore says whether an item is a delete-before. */
public fun isDeleteBefore(it: Item): Boolean = it.collection == LIBRARY_COLLECTION && it.datatype == DELETE_BEFORE_DATATYPE

/** A delete-before's collection, and the cutoff at or before which it deletes that collection's items. */
public data class Cutoff(val collection: String, val before: Long)

/**
 * cutoff reads a delete-before: the collection it deletes from, and its cutoff, from its public
 * part `{"collection": name, "before": ms}`.
 */
public fun cutoff(it: Item): Cutoff {
    require(isDeleteBefore(it)) { "not a delete-before" }
    val bad = "a delete-before's public part is {\"collection\": an app's collection, \"before\": milliseconds}"
    val p = runCatching { part(it.public) }.getOrNull() as? Json.Obj ?: throw IllegalArgumentException(bad)
    val collection = (p["collection"] as? Json.Str)?.value
    val before = (p["before"] as? Json.Num)?.toSafeLong()
    require(collection != null && nameRe.matches(collection) && before != null && before > 0) { bad }
    return Cutoff(collection, before)
}

/** The public part of a delete-before. */
internal fun cutoffPart(collection: String, before: Long): String =
    Json.obj("collection" to Json.Str(collection), "before" to Json.num(before)).write()

/** Filter limits a pull to some collections and some datatypes. An empty list allows all: `Filter()` is every item. */
public data class Filter(val collections: List<String> = emptyList(), val datatypes: List<String> = emptyList())

/** validName checks a collection name, as a pull asks for one. */
public fun validName(collection: String): Boolean = collection == LIBRARY_COLLECTION || nameRe.matches(collection)

private fun Json?.str(): String = when (this) {
    null, Json.Null -> ""
    is Json.Str -> value
    else -> write()
}

private fun Json?.long(): Long = (this as? Json.Num)?.toDouble()?.toLong() ?: 0

private fun Json?.int(): Int = (this as? Json.Num)?.toDouble()?.toInt() ?: 0

/** Reads a push answer. */
internal fun readPushed(v: Json): Pushed {
    val results = ((v as? Json.Obj)?.get("results") as? Json.Arr) ?: throw IllegalArgumentException("push: not an answer")
    return Pushed(
        store = v["store"].str(),
        time = v["time"].long(),
        results = results.items.map { r ->
            val o = r as? Json.Obj ?: Json.Obj(emptyMap())
            Result(
                ok = o["ok"] == Json.Bool(true),
                sequence = o["sequence"].long(),
                current = o["current"]?.takeIf { it != Json.Null }?.let(::fromWire),
                code = o["code"].str(),
                error = o["error"].str(),
            )
        },
    )
}

/** Reads a pull page. */
internal fun readPage(v: Json): Page {
    if (v !is Json.Obj) throw IllegalArgumentException("pull: not an answer")
    return Page(
        store = v["store"].str(),
        items = (v["items"] as? Json.Arr)?.items?.map(::fromWire) ?: emptyList(),
        next = v["next"].long(),
        more = v["more"] == Json.Bool(true),
        time = v["time"].long(),
        cleanup = v["cleanup"].long(),
    )
}

/** Reads limits from the wire. */
internal fun readLimits(v: Json?): Limits {
    val o = v as? Json.Obj ?: return Limits()
    return Limits(o["item_bytes"].int(), o["push_items"].int(), o["push_bytes"].int(), o["page_bytes"].int())
}
