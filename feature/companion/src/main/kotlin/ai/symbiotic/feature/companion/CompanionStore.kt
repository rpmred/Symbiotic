package ai.symbiotic.feature.companion

import ai.symbiotic.core.contracts.storage.SqlDatabase
import java.util.UUID

data class CompanionSession(val id: String, val title: String, val persona: String)

enum class Speaker { USER, COMPANION }

data class Turn(val sessionId: String, val seq: Long, val speaker: Speaker, val text: String, val interrupted: Boolean = false)

/** Conversations in local SQLite. Every read names one session. */
class CompanionStore(private val db: SqlDatabase) {
  init {
    db.transaction {
      db.execute("CREATE TABLE IF NOT EXISTS sessions (id TEXT PRIMARY KEY, title TEXT NOT NULL, persona TEXT NOT NULL)")
      db.execute(
        """CREATE TABLE IF NOT EXISTS turns (
          session_id TEXT NOT NULL REFERENCES sessions (id), seq INTEGER NOT NULL, speaker TEXT NOT NULL,
          text TEXT NOT NULL, interrupted INTEGER NOT NULL, PRIMARY KEY (session_id, seq))""",
      )
    }
  }

  fun create(title: String, persona: String): CompanionSession {
    val session = CompanionSession(UUID.randomUUID().toString(), title, persona)
    db.execute("INSERT INTO sessions VALUES (?, ?, ?)", session.id, title, persona)
    return session
  }

  fun sessions(): List<CompanionSession> =
    db.query("SELECT id, title, persona FROM sessions ORDER BY rowid") {
      CompanionSession(it.string(0)!!, it.string(1)!!, it.string(2)!!)
    }

  fun delete(sessionId: String) = db.transaction {
    db.execute("DELETE FROM turns WHERE session_id = ?", sessionId)
    db.execute("DELETE FROM sessions WHERE id = ?", sessionId)
  }

  fun turns(sessionId: String): List<Turn> =
    db.query("SELECT seq, speaker, text, interrupted FROM turns WHERE session_id = ? ORDER BY seq", sessionId) {
      Turn(sessionId, it.long(0), Speaker.valueOf(it.string(1)!!), it.string(2)!!, it.long(3) != 0L)
    }

  fun append(sessionId: String, speaker: Speaker, text: String, interrupted: Boolean = false): Turn = db.transaction {
    val seq = db.query("SELECT COALESCE(MAX(seq), 0) + 1 FROM turns WHERE session_id = ?", sessionId) { it.long(0) }.first()
    db.execute("INSERT INTO turns VALUES (?, ?, ?, ?, ?)", sessionId, seq, speaker.name, text, if (interrupted) 1 else 0)
    Turn(sessionId, seq, speaker, text, interrupted)
  }
}
