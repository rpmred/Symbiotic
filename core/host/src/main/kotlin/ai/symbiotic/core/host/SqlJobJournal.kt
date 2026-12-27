package ai.symbiotic.core.host

import ai.symbiotic.core.contracts.mesh.Digest
import ai.symbiotic.core.contracts.mesh.JobId
import ai.symbiotic.core.contracts.mesh.JobMilestone
import ai.symbiotic.core.contracts.mesh.JobState
import ai.symbiotic.core.contracts.mesh.RequestOptions
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json

/** The few SQLite calls the journal needs, so the same SQL runs on Android and in JVM tests. */
interface SqlDatabase {
  fun execute(sql: String, vararg args: Any?)

  fun <T> query(sql: String, vararg args: Any?, map: (SqlRow) -> T): List<T>

  fun <T> transaction(block: () -> T): T
}

interface SqlRow {
  fun string(column: Int): String?

  fun long(column: Int): Long
}

class SqlJobJournal(private val db: SqlDatabase) : JobJournal {
  private val mutex = Mutex()

  init {
    db.transaction {
      db.execute(
        """CREATE TABLE IF NOT EXISTS jobs (
          id TEXT PRIMARY KEY, caller TEXT NOT NULL, idem_key TEXT NOT NULL, payload_digest TEXT NOT NULL,
          operation TEXT NOT NULL, input_json TEXT, options_json TEXT NOT NULL, state TEXT NOT NULL,
          attempt INTEGER NOT NULL, outcome_json TEXT, updated_ms INTEGER NOT NULL, UNIQUE (caller, idem_key))""",
      )
      db.execute(
        """CREATE TABLE IF NOT EXISTS milestones (
          job_id TEXT NOT NULL REFERENCES jobs (id), seq INTEGER NOT NULL, state TEXT NOT NULL,
          at_ms INTEGER NOT NULL, attempt INTEGER NOT NULL, detail TEXT NOT NULL, PRIMARY KEY (job_id, seq))""",
      )
    }
  }

  override suspend fun find(callerId: String, idempotencyKey: String) =
    locked { select("caller = ? AND idem_key = ?", callerId, idempotencyKey).firstOrNull() }

  override suspend fun get(id: JobId) = locked { select("id = ?", id.value).firstOrNull() }

  override suspend fun accept(record: JobRecord, atMs: Long): JobMilestone = locked {
    db.transaction {
      val options = Json.encodeToString(RequestOptions.serializer(), record.options)
      if (select("id = ?", record.id.value).isEmpty()) {
        db.execute(
          "INSERT INTO jobs VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, NULL, ?)",
          record.id.value, record.options.callerId, record.options.idempotencyKey, record.payloadDigest.sha256Hex,
          record.operationId, record.inputJson, options, JobState.ACCEPTED.name, record.attempt, atMs,
        )
      } else {
        db.execute(
          "UPDATE jobs SET input_json = ?, options_json = ?, outcome_json = NULL WHERE id = ?",
          record.inputJson, options, record.id.value,
        )
      }
      append(record.id, JobState.ACCEPTED, atMs, record.attempt, "")
    }
  }

  override suspend fun transition(
    id: JobId,
    state: JobState,
    atMs: Long,
    attempt: Int,
    detail: String,
    outcome: StoredOutcome?,
  ): JobMilestone = locked {
    db.transaction {
      if (state.terminal) {
        db.execute(
          "UPDATE jobs SET input_json = NULL, outcome_json = ? WHERE id = ?",
          outcome?.let { Json.encodeToString(StoredOutcome.serializer(), it) }, id.value,
        )
      }
      append(id, state, atMs, attempt, detail)
    }
  }

  override suspend fun milestones(id: JobId, afterSeq: Long) = locked {
    db.query(
      "SELECT seq, state, at_ms, attempt, detail FROM milestones WHERE job_id = ? AND seq > ? ORDER BY seq",
      id.value, afterSeq,
    ) { JobMilestone(id, it.long(0), JobState.valueOf(it.string(1)!!), it.long(2), it.long(3).toInt(), it.string(4)!!) }
  }

  override suspend fun unfinished() = locked { select("state NOT IN ($TERMINAL)") }

  override suspend fun prune(beforeMs: Long): List<JobId> = locked {
    db.transaction {
      val ids = db.query("SELECT id FROM jobs WHERE state IN ($TERMINAL) AND updated_ms < ?", beforeMs) {
        JobId(it.string(0)!!)
      }
      ids.forEach {
        db.execute("DELETE FROM milestones WHERE job_id = ?", it.value)
        db.execute("DELETE FROM jobs WHERE id = ?", it.value)
      }
      ids
    }
  }

  private fun append(id: JobId, state: JobState, atMs: Long, attempt: Int, detail: String): JobMilestone {
    val seq = db.query("SELECT COALESCE(MAX(seq), 0) + 1 FROM milestones WHERE job_id = ?", id.value) { it.long(0) }.single()
    db.execute("INSERT INTO milestones VALUES (?, ?, ?, ?, ?, ?)", id.value, seq, state.name, atMs, attempt, detail)
    db.execute("UPDATE jobs SET state = ?, attempt = ?, updated_ms = ? WHERE id = ?", state.name, attempt, atMs, id.value)
    return JobMilestone(id, seq, state, atMs, attempt, detail)
  }

  private fun select(where: String, vararg args: Any?): List<JobRecord> = db.query(
    "SELECT id, payload_digest, operation, input_json, options_json, state, attempt, outcome_json FROM jobs " +
      "WHERE $where ORDER BY rowid",
    *args,
  ) { row ->
    JobRecord(
      id = JobId(row.string(0)!!),
      payloadDigest = Digest(row.string(1)!!),
      operationId = row.string(2)!!,
      inputJson = row.string(3),
      options = Json.decodeFromString(RequestOptions.serializer(), row.string(4)!!),
      state = JobState.valueOf(row.string(5)!!),
      attempt = row.long(6).toInt(),
      outcome = row.string(7)?.let { Json.decodeFromString(StoredOutcome.serializer(), it) },
    )
  }

  private suspend fun <T> locked(block: () -> T): T = withContext(Dispatchers.IO) { mutex.withLock { block() } }

  private companion object {
    val TERMINAL = JobState.entries.filter { it.terminal }.joinToString { "'${it.name}'" }
  }
}
