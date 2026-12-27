package ai.symbiotic.feature.notebook

import ai.symbiotic.core.contracts.mesh.ChatMessage
import ai.symbiotic.core.contracts.mesh.ChatRole
import ai.symbiotic.core.contracts.mesh.Digest
import ai.symbiotic.core.contracts.mesh.EmbedText
import ai.symbiotic.core.contracts.mesh.EmbedTextInput
import ai.symbiotic.core.contracts.mesh.GenerateText
import ai.symbiotic.core.contracts.mesh.GenerateTextInput
import ai.symbiotic.core.contracts.mesh.JobHandle
import ai.symbiotic.core.contracts.mesh.JobPriority
import ai.symbiotic.core.contracts.mesh.MeshClient
import ai.symbiotic.core.contracts.mesh.ModelPin
import ai.symbiotic.core.contracts.mesh.Outcome
import ai.symbiotic.core.contracts.mesh.Receipt
import ai.symbiotic.core.contracts.mesh.RequestOptions
import ai.symbiotic.core.contracts.mesh.Sampling
import ai.symbiotic.core.contracts.mesh.orThrow
import java.util.UUID
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject

data class Citation(val sourceId: String, val sourceTitle: String, val start: Int, val end: Int, val quote: String)

sealed interface NotebookAnswer {
  /** Every citation was found word for word in its source. */
  data class Grounded(val text: String, val citations: List<Citation>, val receipt: Receipt) : NotebookAnswer

  /** Nothing in the notebook supports an answer, so none is shown as fact. */
  data class NotFound(val reason: String) : NotebookAnswer
}

/** Question answering over local documents. Retrieval is local, and generation goes through the mesh. */
class Notebook(private val store: NotebookStore, private val client: MeshClient) {
  /** Adds embeddings for passages that lack them. Search works without, on words alone. */
  suspend fun embedNewPassages() {
    while (true) {
      val model = io { store.vectorModel() }
      val batch = io { if (model == null) store.anyWithoutVector(BATCH) else store.withoutVector(model, BATCH) }
      if (batch.isEmpty()) return
      val key = "embed/" + Digest.ofParts(model?.sha256Hex.orEmpty(), *batch.map { "${it.id}:${it.text}" }.toTypedArray()).sha256Hex
      val done = client.submit(
        EmbedText, EmbedTextInput(batch.map { it.text }),
        RequestOptions(CALLER, key, priority = JobPriority.BACKGROUND, modelPin = model?.let { ModelPin(it) }),
      ).orThrow().awaitOrCancel().orThrow()
      io { batch.zip(done.value.vectors) { passage, vector -> store.putVector(passage.id, done.receipt.bundleDigest, vector) } }
    }
  }

  suspend fun ask(question: String): NotebookAnswer {
    val passages = retrieve(question)
    if (passages.isEmpty()) return NotebookAnswer.NotFound("No document mentions this")
    val sources = passages.withIndex().joinToString("\n\n") { (i, p) -> "[${i + 1}] ${p.sourceTitle}\n${p.text}" }
    val done = client.submit(
      GenerateText,
      GenerateTextInput(
        messages = listOf(
          ChatMessage(ChatRole.SYSTEM, INSTRUCTIONS),
          ChatMessage(ChatRole.USER, "Passages:\n\n$sources\n\nQuestion: $question"),
        ),
        maxOutputTokens = 384,
        contextTokens = 2_560,
        sampling = Sampling.GREEDY,
        schema = schema,
      ),
      RequestOptions(CALLER, "ask/${UUID.randomUUID()}", priority = JobPriority.INTERACTIVE),
    ).orThrow().awaitOrCancel().orThrow()
    val reply = Json.decodeFromJsonElement(Reply.serializer(), done.value.structured!!)
    val citations = reply.citations.mapNotNull { cited ->
      passages.getOrNull(cited.passage - 1)?.let { locate(it, cited.quote) }
    }.distinct()
    return if (reply.answer.isBlank() || citations.isEmpty()) {
      NotebookAnswer.NotFound("The documents do not answer this")
    } else {
      NotebookAnswer.Grounded(reply.answer, citations, done.receipt)
    }
  }

  private suspend fun retrieve(question: String): List<Passage> {
    val byText = io { store.searchText(question, CANDIDATES) }
    val model = io { store.vectorModel() }
    val byMeaning = model?.let {
      val embedded = client.submit(
        EmbedText, EmbedTextInput(listOf(question)),
        RequestOptions(CALLER, "query/${UUID.randomUUID()}", priority = JobPriority.INTERACTIVE, modelPin = ModelPin(it)),
      ).orThrow().awaitOrCancel()
      // Without the embedding model the words still find passages, so this is not fatal.
      (embedded as? Outcome.Success)?.let { ok -> io { store.searchVector(model, ok.value.vectors.single(), CANDIDATES) } }
    }.orEmpty()
    // Reciprocal rank fusion: the two scores are not on the same scale, but the ranks are.
    val fused = HashMap<Long, Double>()
    for (ranking in listOf(byText, byMeaning)) {
      ranking.forEachIndexed { rank, id -> fused.merge(id, 1.0 / (RANK_OFFSET + rank), Double::plus) }
    }
    return io { store.passages(fused.entries.sortedByDescending { it.value }.take(PASSAGES).map { it.key }) }
  }

  /** Finds [quote] in the passage, ignoring case and line breaks. Null means the model made it up. */
  private fun locate(passage: Passage, quote: String): Citation? {
    val words = quote.trim().trim('"').split(Regex("\\s+")).filter { it.isNotEmpty() }
    if (words.isEmpty()) return null
    val pattern = Regex(words.joinToString("\\s+") { Regex.escape(it) }, RegexOption.IGNORE_CASE)
    val match = pattern.find(passage.text) ?: return null
    val start = passage.start + match.range.first
    return Citation(passage.sourceId, passage.sourceTitle, start, start + match.value.length, match.value)
  }

  @Serializable
  private data class Reply(val answer: String, val citations: List<Cited>)

  @Serializable
  private data class Cited(val passage: Int, val quote: String)

  private companion object {
    const val CALLER = "notebook"
    const val BATCH = 16
    const val CANDIDATES = 12
    const val PASSAGES = 4
    const val RANK_OFFSET = 60
    const val INSTRUCTIONS =
      "Answer the question using only the passages. Reply as JSON with \"answer\" and \"citations\". Each citation has " +
        "the \"passage\" number and a short \"quote\" copied exactly from it. If the passages do not contain the " +
        "answer, use an empty answer and no citations."
    val schema = Json.parseToJsonElement(
      """{"type":"object","additionalProperties":false,"required":["answer","citations"],"properties":{
        "answer":{"type":"string"},
        "citations":{"type":"array","maxItems":4,"items":{"type":"object","additionalProperties":false,
          "required":["passage","quote"],"properties":{
            "passage":{"type":"integer"},"quote":{"type":"string"}}}}}}""",
    ) as JsonObject
  }
}

private suspend fun <O : Any> JobHandle<*, O>.awaitOrCancel(): Outcome<O> = try {
  await()
} catch (e: kotlinx.coroutines.CancellationException) {
  withContext(NonCancellable) { cancel() }
  throw e
}

private suspend fun <T> io(block: () -> T): T = withContext(Dispatchers.IO) { block() }
