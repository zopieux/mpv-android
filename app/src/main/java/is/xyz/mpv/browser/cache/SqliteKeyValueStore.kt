package `is`.xyz.mpv.browser.cache

import android.content.Context
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper
import android.database.sqlite.SQLiteStatement
import `is`.xyz.mpv.browser.prefs.KeyValueStore
import java.io.File

class BrowserMetadataDatabase(context: Context) :
    SQLiteOpenHelper(
        context.applicationContext,
        File(context.applicationContext.cacheDir.apply { mkdirs() }, DB_NAME).absolutePath,
        null,
        DB_VERSION,
    ) {

    override fun onConfigure(db: SQLiteDatabase) {
        super.onConfigure(db)
        db.enableWriteAheadLogging()
    }

    override fun onCreate(db: SQLiteDatabase) {
        db.execSQL(
            """
            CREATE TABLE IF NOT EXISTS $TABLE_NAME (
                ns TEXT NOT NULL,
                k TEXT NOT NULL,
                v TEXT NOT NULL,
                PRIMARY KEY (ns, k)
            )
            """.trimIndent(),
        )
    }

    override fun onUpgrade(db: SQLiteDatabase, oldVersion: Int, newVersion: Int) = Unit

    companion object {
        const val DB_NAME = "browser_metadata.db"
        const val DB_VERSION = 1
        const val TABLE_NAME = "kv_entries"
    }
}

class SqliteKeyValueStore(
    private val dbHelper: BrowserMetadataDatabase,
    private val namespace: String,
) : KeyValueStore {

    override fun getString(key: String): String? {
        val db = dbHelper.readableDatabase
        db.rawQuery(
            "SELECT v FROM ${BrowserMetadataDatabase.TABLE_NAME} WHERE ns = ? AND k = ?",
            arrayOf(namespace, key),
        ).use { cursor ->
            return if (cursor.moveToFirst()) cursor.getString(0) else null
        }
    }

    override fun putString(key: String, value: String) {
        dbHelper.writableDatabase.execSQL(
            SQL_INSERT_OR_REPLACE,
            arrayOf(namespace, key, value),
        )
    }

    override fun putAll(entries: Map<String, String>) {
        if (entries.isEmpty()) return
        execBatch(SQL_INSERT_OR_REPLACE) { stmt ->
            for ((k, v) in entries) {
                stmt.clearBindings()
                stmt.bindString(1, namespace)
                stmt.bindString(2, k)
                stmt.bindString(3, v)
                stmt.executeInsert()
            }
        }
    }

    override fun remove(key: String) {
        dbHelper.writableDatabase.execSQL(
            SQL_DELETE_KEY,
            arrayOf(namespace, key),
        )
    }

    override fun removeAll(keys: Collection<String>) {
        if (keys.isEmpty()) return
        execBatch(SQL_DELETE_KEY) { stmt ->
            for (k in keys) {
                stmt.clearBindings()
                stmt.bindString(1, namespace)
                stmt.bindString(2, k)
                stmt.executeUpdateDelete()
            }
        }
    }

    override fun clear() {
        dbHelper.writableDatabase.execSQL(
            "DELETE FROM ${BrowserMetadataDatabase.TABLE_NAME} WHERE ns = ?",
            arrayOf(namespace),
        )
    }

    override fun allKeys(): Set<String> {
        val db = dbHelper.readableDatabase
        val out = LinkedHashSet<String>()
        db.rawQuery(
            "SELECT k FROM ${BrowserMetadataDatabase.TABLE_NAME} WHERE ns = ?",
            arrayOf(namespace),
        ).use { cursor ->
            while (cursor.moveToNext()) {
                out.add(cursor.getString(0))
            }
        }
        return out
    }

    override fun getAll(): Map<String, String> {
        val db = dbHelper.readableDatabase
        val out = LinkedHashMap<String, String>()
        db.rawQuery(
            "SELECT k, v FROM ${BrowserMetadataDatabase.TABLE_NAME} WHERE ns = ?",
            arrayOf(namespace),
        ).use { cursor ->
            while (cursor.moveToNext()) {
                out[cursor.getString(0)] = cursor.getString(1)
            }
        }
        return out
    }

    private inline fun execBatch(sql: String, block: (SQLiteStatement) -> Unit) {
        val db = dbHelper.writableDatabase
        db.beginTransaction()
        try {
            db.compileStatement(sql).use(block)
            db.setTransactionSuccessful()
        } finally {
            db.endTransaction()
        }
    }

    companion object {
        private const val SQL_INSERT_OR_REPLACE =
            "INSERT OR REPLACE INTO ${BrowserMetadataDatabase.TABLE_NAME} (ns, k, v) VALUES (?, ?, ?)"
        private const val SQL_DELETE_KEY =
            "DELETE FROM ${BrowserMetadataDatabase.TABLE_NAME} WHERE ns = ? AND k = ?"
    }
}
