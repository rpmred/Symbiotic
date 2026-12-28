package ai.symbiotic.core.host.testing

import ai.symbiotic.core.contracts.storage.SqlDatabase
import ai.symbiotic.core.contracts.storage.SqlRow
import java.io.File
import java.sql.Connection
import java.sql.DriverManager
import java.sql.ResultSet

/**
 * SQLite over JDBC, in memory unless a file is given. All threads share one connection, so each call
 * holds a lock, as Android's database does for a transaction.
 */
class TestDatabase(file: File? = null) : SqlDatabase, AutoCloseable {
  private val connection: Connection = DriverManager.getConnection("jdbc:sqlite:${file?.path ?: ":memory:"}")

  override fun execute(sql: String, vararg args: Any?) = synchronized(connection) {
    connection.prepareStatement(sql).use { st ->
      args.forEachIndexed { i, v -> st.setObject(i + 1, v) }
      st.execute()
    }
    Unit
  }

  override fun <T> query(sql: String, vararg args: Any?, map: (SqlRow) -> T): List<T> =
    synchronized(connection) {
      connection.prepareStatement(sql).use { st ->
        args.forEachIndexed { i, v -> st.setObject(i + 1, v) }
        st.executeQuery().use { rs -> buildList { while (rs.next()) add(map(Row(rs))) } }
      }
    }

  override fun <T> transaction(block: () -> T): T = synchronized(connection) {
    connection.autoCommit = false
    try {
      block().also { connection.commit() }
    } catch (e: Throwable) {
      connection.rollback()
      throw e
    } finally {
      connection.autoCommit = true
    }
  }

  override fun close() = connection.close()

  private class Row(private val rs: ResultSet) : SqlRow {
    override fun string(column: Int): String? = rs.getString(column + 1)

    override fun long(column: Int): Long = rs.getLong(column + 1)
  }
}
