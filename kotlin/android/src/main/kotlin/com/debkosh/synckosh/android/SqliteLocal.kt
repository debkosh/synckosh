package com.debkosh.synckosh.android

import android.content.ContentValues
import android.content.Context
import android.database.Cursor
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper
import com.debkosh.synckosh.Entry
import com.debkosh.synckosh.Local
import com.debkosh.synckosh.itemFromJson
import com.debkosh.synckosh.toJson

/**
 * SqliteLocal is a Local in the platform's SQLite, in a database file of its own, so it never
 * shares a schema with the app's. Each entry is a row: the item as it goes on the wire, and the
 * replica's marks. Writes that go together are one transaction. Close it when the app is done
 * with sync.
 */
public class SqliteLocal(context: Context, name: String = "synckosh.db") : Local, AutoCloseable {
    private val helper = object : SQLiteOpenHelper(context.applicationContext, name, null, 1) {
        override fun onCreate(db: SQLiteDatabase) {
            db.execSQL(
                "CREATE TABLE entries (collection TEXT NOT NULL, guid TEXT NOT NULL, item TEXT NOT NULL, " +
                    "pending INTEGER NOT NULL, locked INTEGER NOT NULL, sent INTEGER NOT NULL, PRIMARY KEY (collection, guid)) WITHOUT ROWID",
            )
            db.execSQL("CREATE INDEX entries_pending ON entries (pending) WHERE pending = 1")
            db.execSQL("CREATE TABLE meta (key TEXT PRIMARY KEY NOT NULL, value TEXT NOT NULL) WITHOUT ROWID")
        }

        override fun onUpgrade(db: SQLiteDatabase, oldVersion: Int, newVersion: Int) {}
    }

    private val db: SQLiteDatabase get() = helper.writableDatabase

    override fun get(collection: String, guid: String): Entry? =
        query("collection = ? AND guid = ?", arrayOf(collection, guid)).firstOrNull()

    override fun put(entries: List<Entry>) {
        if (entries.isEmpty()) return
        tx {
            for (e in entries) {
                val v = ContentValues(6)
                v.put("collection", e.item.collection)
                v.put("guid", e.item.guid)
                v.put("item", e.item.toJson())
                v.put("pending", if (e.pending) 1 else 0)
                v.put("locked", if (e.locked) 1 else 0)
                v.put("sent", e.sent)
                db.insertWithOnConflict("entries", null, v, SQLiteDatabase.CONFLICT_REPLACE)
            }
        }
    }

    override fun remove(collection: String, guids: List<String>) {
        if (guids.isEmpty()) return
        tx { for (g in guids) db.delete("entries", "collection = ? AND guid = ?", arrayOf(collection, g)) }
    }

    override fun entries(collection: String): List<Entry> =
        if (collection.isEmpty()) query(null, null) else query("collection = ?", arrayOf(collection))

    override fun pending(): List<Entry> = query("pending = 1", null)

    override fun meta(key: String): String? =
        db.query("meta", arrayOf("value"), "key = ?", arrayOf(key), null, null, null).use { c ->
            if (c.moveToFirst()) c.getString(0) else null
        }

    override fun setMeta(key: String, value: String?) {
        if (value == null) {
            db.delete("meta", "key = ?", arrayOf(key))
        } else {
            val v = ContentValues(2)
            v.put("key", key)
            v.put("value", value)
            db.insertWithOnConflict("meta", null, v, SQLiteDatabase.CONFLICT_REPLACE)
        }
    }

    override fun close() {
        helper.close()
    }

    private fun query(where: String?, args: Array<String>?): List<Entry> =
        db.query("entries", arrayOf("item", "pending", "locked", "sent"), where, args, null, null, "collection, guid").use(::read)

    private fun read(c: Cursor): List<Entry> {
        val out = ArrayList<Entry>(c.count)
        while (c.moveToNext()) {
            out.add(Entry(itemFromJson(c.getString(0)), pending = c.getInt(1) != 0, locked = c.getInt(2) != 0, sent = c.getLong(3)))
        }
        return out
    }

    private inline fun tx(block: () -> Unit) {
        val d = db
        d.beginTransaction()
        try {
            block()
            d.setTransactionSuccessful()
        } finally {
            d.endTransaction()
        }
    }
}
