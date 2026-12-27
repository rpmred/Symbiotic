package ai.symbiotic.core.host

import ai.symbiotic.core.contracts.mesh.DeltaOverrunException
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flow

/** A bounded window of ordered deltas. Writers never wait for readers. */
internal class DeltaLog<D : Any>(private val window: Int) {
  private val items = ArrayDeque<D>()
  private var firstIndex = 0L
  private val state = MutableStateFlow(State(end = 0L, closed = false))

  private data class State(val end: Long, val closed: Boolean)

  @Synchronized
  fun append(item: D) {
    if (state.value.closed) return
    items.addLast(item)
    if (items.size > window) {
      items.removeFirst()
      firstIndex++
    }
    state.value = state.value.copy(end = firstIndex + items.size)
  }

  /** Drops a failed attempt's output, so a retry cannot be read as its continuation. */
  @Synchronized
  fun reset() {
    items.clear()
    firstIndex = state.value.end
  }

  @Synchronized
  fun close() {
    state.value = state.value.copy(closed = true)
  }

  fun read(): Flow<D> = flow {
    var next = synchronized(this@DeltaLog) { firstIndex }
    while (true) {
      val now = state.first { it.end > next || it.closed }
      if (now.end <= next) return@flow
      val batch = synchronized(this@DeltaLog) {
        if (next < firstIndex) throw DeltaOverrunException(firstIndex - next)
        items.drop((next - firstIndex).toInt())
      }
      batch.forEach { emit(it) }
      next += batch.size
    }
  }
}
