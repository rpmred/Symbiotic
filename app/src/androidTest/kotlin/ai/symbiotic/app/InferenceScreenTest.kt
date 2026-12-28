package ai.symbiotic.app

import ai.symbiotic.core.contracts.mesh.GenerateText
import ai.symbiotic.core.domain.ProjectCommand
import ai.symbiotic.core.host.install.StarterCatalog
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertTextContains
import androidx.compose.ui.test.assertTextEquals
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.isEnabled
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollToNode
import androidx.compose.ui.test.performTextInput
import androidx.test.ext.junit.runners.AndroidJUnit4
import kotlinx.coroutines.runBlocking
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

/** Uses the inference screen as a person would, with a real model. Run it after the gates, which install one. */
@RunWith(AndroidJUnit4::class)
class InferenceScreenTest {
  @get:Rule
  val composeRule = createAndroidComposeRule<MainActivity>()

  private val container get() = (composeRule.activity.applicationContext as SymbioticApplication).container

  @Before
  fun openScreen() {
    runBlocking {
      container.installer.ensureInstalled(StarterCatalog.qwen25Gguf.digest)
      container.host.activate(GenerateText.id, StarterCatalog.qwen25Gguf.digest).getOrThrow()
    }
    composeRule.onNodeWithTag("mesh_hub_list").performScrollToNode(hasTestTag("open_inference"))
    composeRule.onNodeWithTag("open_inference").performClick()
    composeRule.waitUntil(10_000) { exists(hasTestTag("inference_list")) }
  }

  @Test
  fun aPromptShowsItsAnswerAndReceiptAndCanBeCancelled() {
    type("prompt", "What is the capital of France?")
    click(hasTestTag("generate"))
    waitFor(hasTestTag("receipt"))
    show(hasTestTag("receipt"))
    composeRule.onNodeWithTag("receipt").assertTextContains("llama.cpp", substring = true)
    composeRule.onNodeWithTag("output").assertIsDisplayed()

    type("prompt", " Write a very long story about it.")
    click(hasTestTag("generate"))
    waitFor(hasTestTag("cancel"))
    composeRule.onNodeWithTag("cancel").performClick()
    composeRule.waitUntil(30_000) { exists(hasText("Cancelled")) }
  }

  @Test
  fun theNotebookAnswersFromAnAddedDocument() {
    type("document_title", "Opening hours")
    type("document_text", "The bakery opens at seven in the morning. It closes at four in the afternoon.")
    click(hasText("Add document"))
    composeRule.waitUntil(120_000) { exists(hasText("Added", substring = true)) }
    type("question", "When does the bakery open?")
    click(hasText("Ask"))
    waitFor(hasTestTag("answer"))
    composeRule.onNodeWithTag("answer").assertTextContains("seven", substring = true)
  }

  @Test
  fun anEditIsUndoneAndRedone() {
    val project = container.project
    val beat = project.project.value.beats.first()
    val before = beat.script
    val after = "Written by a test."
    runBlocking { project.dispatch(listOf(ProjectCommand.SetScript(beat.id, after)), project.project.value.revision) }
    show(hasTestTag("script"))
    composeRule.waitUntil(5_000) { exists(hasText(after)) }
    click(hasText("Undo"))
    composeRule.waitUntil(5_000) { !exists(hasText(after)) }
    composeRule.onNodeWithTag("script").assertTextEquals(before.ifEmpty { "This part has no script yet." })
    click(hasText("Redo"))
    composeRule.waitUntil(5_000) { exists(hasText(after)) }
  }

  @Test
  fun theVoiceConversationOpensAndEnds() {
    click(hasTestTag("voice_start"))
    composeRule.waitUntil(60_000) { exists(hasText("Interrupt")) }
    click(hasText("End"))
    composeRule.waitUntil(10_000) { exists(hasTestTag("voice_start")) }
  }

  private fun exists(matcher: SemanticsMatcher) = composeRule.onAllNodes(matcher).fetchSemanticsNodes().isNotEmpty()

  /** The screen is a lazy list, so a part that is not on screen does not exist yet. */
  private fun show(matcher: SemanticsMatcher) {
    composeRule.onNodeWithTag("inference_list").performScrollToNode(matcher)
  }

  private fun click(matcher: SemanticsMatcher) {
    show(matcher)
    composeRule.waitUntil(60_000) { exists(matcher and isEnabled()) }
    composeRule.onNode(matcher).performClick()
  }

  private fun type(tag: String, text: String) {
    show(hasTestTag(tag))
    composeRule.onNodeWithTag(tag).performTextInput(text)
  }

  private fun waitFor(matcher: SemanticsMatcher) = composeRule.waitUntil(180_000) { exists(matcher) }
}
