package ai.symbiotic.app.data

import ai.symbiotic.core.contracts.storage.SqlDatabase
import ai.symbiotic.core.contracts.storage.SqlRow
import android.content.Context
import android.database.Cursor
import android.database.sqlite.SQLiteCursor
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteProgram

/** Android's own SQLite. [name] may be an absolute path. Statements in one transaction share a connection, as the callers expect. */
class AndroidSqlDatabase(context: Context, name: String) : SqlDatabase, AutoCloseable {
  private val db: SQLiteDatabase = context.openOrCreateDatabase(name, Context.MODE_ENABLE_WRITE_AHEAD_LOGGING, null)

  override fun execute(sql: String, vararg args: Any?) = db.execSQL(sql, args)

  override fun <T> query(sql: String, vararg args: Any?, map: (SqlRow) -> T): List<T> {
    // rawQuery() only binds strings, which compare differently from numbers.
    val factory = SQLiteDatabase.CursorFactory { _, driver, table, query ->
      args.forEachIndexed { i, value -> query.bind(i + 1, value) }
      SQLiteCursor(driver, table, query)
    }
    return db.rawQueryWithFactory(factory, sql, null, "").use { cursor ->
      val row = Row(cursor)
      buildList { while (cursor.moveToNext()) add(map(row)) }
    }
  }

  override fun <T> transaction(block: () -> T): T {
    db.beginTransaction()
    try {
      return block().also { db.setTransactionSuccessful() }
    } finally {
      db.endTransaction()
    }
  }

  override fun close() = db.close()

  private fun SQLiteProgram.bind(index: Int, value: Any?) = when (value) {
    null -> bindNull(index)
    is Int -> bindLong(index, value.toLong())
    is Long -> bindLong(index, value)
    is Double -> bindDouble(index, value)
    is String -> bindString(index, value)
    else -> throw IllegalArgumentException("Cannot bind ${value.javaClass}")
  }

  private class Row(private val cursor: Cursor) : SqlRow {
    override fun string(column: Int): String? = cursor.getString(column)

    override fun long(column: Int): Long = cursor.getLong(column)
  }
}
