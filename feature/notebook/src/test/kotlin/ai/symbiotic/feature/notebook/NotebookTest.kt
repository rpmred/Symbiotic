package ai.symbiotic.feature.notebook

import ai.symbiotic.core.contracts.mesh.GenerateTextInput
import ai.symbiotic.core.host.testing.JdbcDatabase
import ai.symbiotic.core.host.testing.LocalStubs
import ai.symbiotic.core.host.testing.withHost
import kotlin.io.path.createTempDirectory
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class NotebookTest {
  private val dir = createTempDirectory("notebook").toFile()
  private val fact = "The lighthouse keeper's cat is named\nBarnacle and she is eleven years old."
  private val document = "Harbour notes.\n\n" + "The tide tables were revised in spring. ".repeat(60) + fact +
    "\n\n" + "Boats queue at the north pier. ".repeat(60)

  @After
  fun tearDown() {
    dir.deleteRecursively()
  }

  /** Quotes the passage that holds [quote], the way a grounded model would. */
  private fun citing(input: GenerateTextInput, answer: String, quote: String): String {
    val passages = input.messages.last().text.substringBefore("\n\nQuestion:")
    val number = Regex("\\[(\\d+)]").findAll(passages.substringBefore("Barnacle")).last().groupValues[1]
    return """{"answer":"$answer","citations":[{"passage":$number,"quote":"$quote"}]}"""
  }

  @Test
  fun answersWithSourceSpansAfterARestart() {
    val file = dir.resolve("notebook.db")
    JdbcDatabase(file).use { db ->
      val store = NotebookStore(db)
      assertEquals(store.add("Harbour", document), store.add("Harbour", document))
      store.add("Recipes", "Boil the rice. ".repeat(200))
      assertEquals(2, store.sources().size)
    }
    JdbcDatabase(file).use { db ->
      val stub = LocalStubs(reply = { input, _, _ -> citing(input, "Barnacle", "the lighthouse keeper's cat is named Barnacle") })
      withHost(listOf(stub), listOf(stub)) { host, _ ->
        val notebook = Notebook(NotebookStore(db), host)
        notebook.embedNewPassages()
        assertTrue(NotebookStore(db).anyWithoutVector(1).isEmpty())
        val answer = notebook.ask("What is the name of the lighthouse keeper's cat?") as NotebookAnswer.Grounded
        val citation = answer.citations.single()
        assertEquals("Harbour", citation.sourceTitle)
        assertEquals("The lighthouse keeper's cat is named\nBarnacle", document.substring(citation.start, citation.end))
      }
    }
  }

  @Test
  fun anInventedQuoteIsNotPresentedAsFact() {
    val store = NotebookStore(JdbcDatabase())
    store.add("Harbour", document)
    val stub = LocalStubs(reply = { input, _, _ -> citing(input, "Rex", "the cat is named Rex") })
    withHost(listOf(stub), listOf(stub)) { host, _ ->
      val notebook = Notebook(store, host)
      assertTrue(notebook.ask("What is the cat named?") is NotebookAnswer.NotFound)
      assertTrue(notebook.ask("zymurgy") is NotebookAnswer.NotFound)
    }
  }

  @Test
  fun removingADocumentRemovesItFromSearch() {
    val store = NotebookStore(JdbcDatabase())
    val source = store.add("Harbour", document)
    assertTrue(store.searchText("Barnacle", 5).isNotEmpty())
    store.remove(source.id)
    assertTrue(store.searchText("Barnacle", 5).isEmpty())
  }

  @Test
  fun passagesCoverTheWholeText() {
    for (text in listOf(document, "x".repeat(5_000), "😀".repeat(2_000), "short")) {
      val spans = Chunker.split(text)
      assertEquals(0, spans.first().first)
      assertEquals(text.length, spans.last().last + 1)
      spans.zipWithNext().forEach { (a, b) -> assertTrue(b.first in a.first + 1..a.last + 1) }
      spans.forEach { assertTrue(!text[it.first].isLowSurrogate() && !text[it.last].isHighSurrogate()) }
    }
  }
}
