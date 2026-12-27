package ai.symbiotic.core.contracts.storage

/** The few SQLite calls local storage needs, so the same SQL runs on Android and in JVM tests. */
interface SqlDatabase {
  fun execute(sql: String, vararg args: Any?)

  fun <T> query(sql: String, vararg args: Any?, map: (SqlRow) -> T): List<T>

  fun <T> transaction(block: () -> T): T
}

interface SqlRow {
  fun string(column: Int): String?

  fun long(column: Int): Long
}
