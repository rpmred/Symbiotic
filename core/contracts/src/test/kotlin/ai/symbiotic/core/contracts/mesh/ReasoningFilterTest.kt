package ai.symbiotic.core.contracts.mesh

import org.junit.Assert.assertEquals
import org.junit.Test

class ReasoningFilterTest {
  private fun filter(text: String, size: Int): String {
    val filter = ReasoningFilter()
    return text.chunked(size).joinToString("") { filter.append(it) } + filter.finish()
  }

  @Test
  fun hidesReasoningHoweverTheTextIsCut() {
    for (size in 1..12) {
      assertEquals("Paris", filter("<think>\nfrance?\n</think>\n\nParis", size))
      assertEquals("Paris <think>", filter("Paris <think>", size))
      assertEquals("<th", filter("<th", size))
      assertEquals("", filter("<think>never closed", size))
    }
  }
}
