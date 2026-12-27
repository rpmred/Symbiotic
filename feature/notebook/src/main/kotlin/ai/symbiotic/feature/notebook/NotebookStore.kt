package ai.symbiotic.feature.notebook

import ai.symbiotic.core.contracts.mesh.Digest
import ai.symbiotic.core.contracts.storage.SqlDatabase
import kotlin.math.ln
import kotlin.math.sqrt
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.builtins.serializer
import kotlinx.serialization.json.Json

data class NotebookSource(val id: String, val title: String, val text: String)

/** [start] and [end] are character offsets into the source's text, so a citation can be highlighted. */
data class Passage(val id: Long, val sourceId: String, val sourceTitle: String, val start: Int, val end: Int, val text: String)

/** Sources, their passages and a full-text index, all in local SQLite. */
class NotebookStore(private val db: SqlDatabase) {
  init {
    db.transaction {
      db.execute("CREATE TABLE IF NOT EXISTS sources (id TEXT PRIMARY KEY, title TEXT NOT NULL, text TEXT NOT NULL)")
      db.execute(
        """CREATE TABLE IF NOT EXISTS passages (
          id INTEGER PRIMARY KEY AUTOINCREMENT, source_id TEXT NOT NULL REFERENCES sources (id),
          start_char INTEGER NOT NULL, end_char INTEGER NOT NULL, text TEXT NOT NULL)""",
      )
      db.execute(
        """CREATE TABLE IF NOT EXISTS vectors (
          passage_id INTEGER PRIMARY KEY REFERENCES passages (id), model TEXT NOT NULL, vector TEXT NOT NULL)""",
      )
      // FTS4, because Android's SQLite does not include FTS5.
      db.execute("CREATE VIRTUAL TABLE IF NOT EXISTS passage_index USING fts4(text, tokenize=unicode61)")
    }
  }

  /** The id is the digest of the content, so adding the same document twice keeps one copy. */
  fun add(title: String, text: String): NotebookSource {
    require(text.isNotBlank()) { "The document is empty" }
    require(text.length <= MAX_CHARS) { "The document is longer than $MAX_CHARS characters" }
    val source = NotebookSource(Digest.ofParts(title, text).sha256Hex, title, text)
    db.transaction {
      if (get(source.id) != null) return@transaction
      db.execute("INSERT INTO sources VALUES (?, ?, ?)", source.id, title, text)
      for (span in Chunker.split(text)) {
        val passage = text.substring(span)
        db.execute(
          "INSERT INTO passages (source_id, start_char, end_char, text) VALUES (?, ?, ?, ?)",
          source.id, span.first, span.last + 1, passage,
        )
        db.execute("INSERT INTO passage_index (docid, text) VALUES (last_insert_rowid(), ?)", passage)
      }
    }
    return source
  }

  fun remove(sourceId: String) = db.transaction {
    val ours = "(SELECT id FROM passages WHERE source_id = ?)"
    db.execute("DELETE FROM passage_index WHERE docid IN $ours", sourceId)
    db.execute("DELETE FROM vectors WHERE passage_id IN $ours", sourceId)
    db.execute("DELETE FROM passages WHERE source_id = ?", sourceId)
    db.execute("DELETE FROM sources WHERE id = ?", sourceId)
  }

  fun sources(): List<NotebookSource> =
    db.query("SELECT id, title, text FROM sources ORDER BY title") { NotebookSource(it.string(0)!!, it.string(1)!!, it.string(2)!!) }

  fun get(id: String): NotebookSource? =
    db.query("SELECT id, title, text FROM sources WHERE id = ?", id) {
      NotebookSource(it.string(0)!!, it.string(1)!!, it.string(2)!!)
    }.firstOrNull()

  /** Passages that share words with [question], best first. Rare words count for more. */
  fun searchText(question: String, limit: Int): List<Long> {
    val words = Regex("[\\p{L}\\p{N}]+").findAll(question.lowercase()).map { it.value }.distinct().take(MAX_QUERY_WORDS)
    val total = db.query("SELECT COUNT(*) FROM passages") { it.long(0) }.first()
    val scores = HashMap<Long, Double>()
    for (word in words) {
      val matches = db.query("SELECT docid FROM passage_index WHERE passage_index MATCH ?", "\"$word\"") { it.long(0) }
      val weight = ln(1.0 + total.toDouble() / (matches.size + 0.5))
      matches.forEach { scores.merge(it, weight, Double::plus) }
    }
    return scores.entries.sortedWith(compareByDescending<Map.Entry<Long, Double>> { it.value }.thenBy { it.key })
      .take(limit).map { it.key }
  }

  fun withoutVector(model: Digest, limit: Int): List<Passage> =
    passages("p.id NOT IN (SELECT passage_id FROM vectors WHERE model = ?) ORDER BY p.id LIMIT $limit", model.sha256Hex)

  fun anyWithoutVector(limit: Int): List<Passage> =
    passages("p.id NOT IN (SELECT passage_id FROM vectors) ORDER BY p.id LIMIT $limit")

  fun putVector(passageId: Long, model: Digest, vector: List<Float>) {
    db.execute("INSERT OR REPLACE INTO vectors VALUES (?, ?, ?)", passageId, model.sha256Hex, Json.encodeToString(vectorSerializer, vector))
  }

  /** The model that produced the stored vectors. Vectors from different models cannot be compared. */
  fun vectorModel(): Digest? =
    db.query("SELECT model FROM vectors GROUP BY model ORDER BY COUNT(*) DESC LIMIT 1") { Digest(it.string(0)!!) }.firstOrNull()

  fun searchVector(model: Digest, query: List<Float>, limit: Int): List<Long> =
    db.query("SELECT passage_id, vector FROM vectors WHERE model = ?", model.sha256Hex) {
      it.long(0) to cosine(query, Json.decodeFromString(vectorSerializer, it.string(1)!!))
    }.sortedByDescending { it.second }.take(limit).map { it.first }

  /** Returns the passages in the order of [ids]. */
  fun passages(ids: List<Long>): List<Passage> {
    if (ids.isEmpty()) return emptyList()
    val found = passages("p.id IN (${ids.joinToString()})").associateBy { it.id }
    return ids.mapNotNull { found[it] }
  }

  private fun passages(where: String, vararg args: Any?): List<Passage> = db.query(
    """SELECT p.id, p.source_id, s.title, p.start_char, p.end_char, p.text
      FROM passages p JOIN sources s ON s.id = p.source_id WHERE $where""",
    *args,
  ) { Passage(it.long(0), it.string(1)!!, it.string(2)!!, it.long(3).toInt(), it.long(4).toInt(), it.string(5)!!) }

  private fun cosine(a: List<Float>, b: List<Float>): Double {
    if (a.size != b.size) return -1.0
    var dot = 0.0
    var normA = 0.0
    var normB = 0.0
    for (i in a.indices) {
      dot += a[i] * b[i]
      normA += a[i] * a[i]
      normB += b[i] * b[i]
    }
    return if (normA == 0.0 || normB == 0.0) -1.0 else dot / sqrt(normA * normB)
  }

  private companion object {
    const val MAX_QUERY_WORDS = 32

    /** Android cannot read a row larger than two megabytes. */
    const val MAX_CHARS = 400_000
    val vectorSerializer = ListSerializer(Float.serializer())
  }
}

internal object Chunker {
  private const val TARGET = 700
  private const val OVERLAP = 120

  /** Splits at paragraph, sentence or word ends, with some overlap so a fact is not cut in two. */
  fun split(text: String): List<IntRange> {
    val spans = mutableListOf<IntRange>()
    var start = 0
    while (start < text.length) {
      val hardEnd = minOf(start + TARGET, text.length)
      val end = if (hardEnd == text.length) hardEnd else breakBefore(text, start + TARGET / 2, hardEnd)
      if (text.substring(start, end).isNotBlank()) spans += start until end
      if (end == text.length) break
      start = wordStart(text, end - OVERLAP, end)
    }
    return spans
  }

  private fun breakBefore(text: String, from: Int, to: Int): Int {
    for (separator in listOf("\n\n", "\n", ". ", " ")) {
      val at = text.lastIndexOf(separator, to - separator.length)
      if (at >= from) return at + separator.length
    }
    return if (text[to - 1].isHighSurrogate()) to - 1 else to
  }

  private fun wordStart(text: String, from: Int, end: Int): Int {
    val space = text.indexOf(' ', from)
    if (space in from until end - 1) return space + 1
    return if (text[from].isLowSurrogate()) from + 1 else from
  }
}
