package ai.symbiotic.core.host.testing

import ai.symbiotic.app.data.AndroidSqlDatabase
import ai.symbiotic.core.contracts.storage.SqlDatabase
import androidx.test.platform.app.InstrumentationRegistry
import java.io.File

/** Stands in for the JDBC fixture, so the shared tests use the database that the application uses. */
class TestDatabase private constructor(private val db: AndroidSqlDatabase) : SqlDatabase by db, AutoCloseable {
  constructor(file: File? = null) : this(
    AndroidSqlDatabase(
      InstrumentationRegistry.getInstrumentation().targetContext,
      (file ?: File.createTempFile("test", ".db").apply { deleteOnExit() }).absolutePath,
    ),
  )

  override fun close() = db.close()
}
