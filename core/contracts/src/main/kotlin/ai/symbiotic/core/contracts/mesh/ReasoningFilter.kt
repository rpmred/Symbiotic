package ai.symbiotic.core.contracts.mesh

/** Removes a leading `<think>` block from streamed text, so reasoning never reaches a caller. */
class ReasoningFilter {
  private enum class State { UNDECIDED, REASONING, SKIPPING_BLANKS, VISIBLE }

  private var state = State.UNDECIDED
  private val held = StringBuilder()

  /** Returns the part of [piece], and of text held back earlier, that may be shown now. */
  fun append(piece: String): String {
    if (state == State.VISIBLE) return piece
    held.append(piece)
    if (state == State.UNDECIDED) {
      val start = held.trimStart()
      if (start.length < OPEN.length && OPEN.startsWith(start)) return ""
      state = if (start.startsWith(OPEN)) State.REASONING else State.VISIBLE
    }
    if (state == State.REASONING) {
      val end = held.indexOf(CLOSE)
      if (end < 0) return ""
      held.delete(0, end + CLOSE.length)
      state = State.SKIPPING_BLANKS
    }
    if (state == State.SKIPPING_BLANKS) {
      held.delete(0, held.length - held.trimStart().length)
      if (held.isEmpty()) return ""
      state = State.VISIBLE
    }
    return finish()
  }

  /** Returns text that was held because it might have started a reasoning block. */
  fun finish(): String = if (state == State.REASONING) "" else held.toString().also { held.clear() }

  private companion object {
    const val OPEN = "<think>"
    const val CLOSE = "</think>"
  }
}
