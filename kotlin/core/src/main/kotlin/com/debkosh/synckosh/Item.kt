package com.debkosh.synckosh

/**
 * Item is one synced thing. `public` is plain: the server and a device that hasn't unlocked can
 * read it. `private` is plain on the device and sealed on the wire. Both are JSON text, of any
 * JSON value, or null for none; the JSON null is none too. `base` is the sequence number of the
 * version an edit was made from, 0 for none. `identity` is for the server's index: a hash of what
 * makes two items one thing, set by the device as it sends an item and never trusted by a device.
 * `sequence` and `deletedAt` are set by the server, 0 when unset.
 */
public data class Item(
    val collection: String,
    val datatype: String,
    val guid: String,
    /** When the edit was made: the device's clock, in milliseconds. */
    val timestamp: Long = 0,
    val deleted: Boolean = false,
    val public: String? = null,
    val private: String? = null,
    val base: Long = 0,
    val identity: String = "",
    val sequence: Long = 0,
    /** The server's clock, in milliseconds, when it stored the delete. */
    val deletedAt: Long = 0,
)

/** A part as parsed JSON, or null for none. */
internal fun part(text: String?): Json? {
    if (text == null) return null
    val v = Json.parse(text)
    return if (v == Json.Null) null else v
}

/** A parsed part as text, or null for none. */
internal fun partText(v: Json?): String? = if (v == null || v == Json.Null) null else v.write()

/** JSON of a part, or null when there is none. */
internal fun json(text: String?): String = part(text)?.write() ?: "null"

/** The item with its parts in compact JSON, and the JSON null as none: how the replica keeps them. */
internal fun Item.normalized(): Item = copy(public = partText(part(public)), private = partText(part(private)))

/**
 * toWire is an item as the wire carries it, with its keys in order, so one item is always the
 * same JSON.
 */
internal fun toWire(it: Item): Json.Obj {
    val m = sortedMapOf<String, Json>()
    m["collection"] = Json.Str(it.collection)
    m["datatype"] = Json.Str(it.datatype)
    m["guid"] = Json.Str(it.guid)
    m["timestamp"] = Json.num(it.timestamp)
    m["deleted"] = Json.Bool(it.deleted)
    part(it.public)?.let { m["public"] = it }
    part(it.private)?.let { m["private"] = it }
    if (it.base != 0L) m["base"] = Json.num(it.base)
    if (it.identity.isNotEmpty()) m["identity"] = Json.Str(it.identity)
    if (it.sequence != 0L) m["sequence"] = Json.num(it.sequence)
    if (it.deletedAt != 0L) m["deleted_at"] = Json.num(it.deletedAt)
    return Json.Obj(m)
}

/** The size of an item as JSON on the wire, in bytes. */
internal fun wireSize(it: Item): Int = utf8(toWire(it).write()).size

private fun field(m: Json.Obj, k: String): Json? = m[k]?.takeIf { it != Json.Null }

private fun str(m: Json.Obj, k: String): String = when (val v = field(m, k)) {
    null -> ""
    is Json.Str -> v.value
    else -> throw IllegalArgumentException("item $k: ${v.write()}")
}

private fun long(m: Json.Obj, k: String, unsigned: Boolean): Long = when (val v = field(m, k)) {
    null -> 0
    is Json.Num -> v.toSafeLong()?.takeIf { !unsigned || it >= 0 } ?: throw IllegalArgumentException("item $k: ${v.text}")
    else -> throw IllegalArgumentException("item $k: ${v.write()}")
}

/** fromWire reads an item from the wire. It throws for a field of the wrong type. */
internal fun fromWire(w: Json): Item {
    if (w !is Json.Obj) throw IllegalArgumentException("item: not a JSON object")
    val deleted = when (val v = field(w, "deleted")) {
        null -> false
        is Json.Bool -> v.value
        else -> throw IllegalArgumentException("item deleted: ${v.write()}")
    }
    return Item(
        collection = str(w, "collection"),
        datatype = str(w, "datatype"),
        guid = str(w, "guid"),
        timestamp = long(w, "timestamp", false),
        deleted = deleted,
        public = partText(field(w, "public")),
        private = partText(field(w, "private")),
        base = long(w, "base", true),
        identity = str(w, "identity"),
        sequence = long(w, "sequence", true),
        deletedAt = long(w, "deleted_at", false),
    )
}

/** The item as one line of JSON, as the wire carries it: for a Local to store, or an app to export. */
public fun Item.toJson(): String = toWire(this).write()

/** Reads an item written by toJson, or by any device or server as the wire carries it. */
public fun itemFromJson(json: String): Item = fromWire(Json.parse(json))
