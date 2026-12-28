package ai.symbiotic.core.host

import ai.symbiotic.core.contracts.mesh.JobPriority
import ai.symbiotic.core.contracts.mesh.SlotClass
import kotlin.coroutines.resume
import kotlinx.coroutines.CancellableContinuation
import kotlinx.coroutines.suspendCancellableCoroutine

/** What a queued request needs. It holds no memory or accelerator while it waits. */
class SlotRequest(
  val key: ModelKey,
  val slotClass: SlotClass,
  /** False for remote providers, which use none of this device's accelerators. */
  val local: Boolean,
  /** True when the model has weights to keep in memory. */
  val hasWeights: Boolean,
  val callerId: String,
  val priority: JobPriority,
  val deadlineMs: Long?,
  val expectedMs: Long,
  val enqueuedAtMs: Long,
)

enum class SchedulerMode {
  /** One heavy slot, first come first served. The baseline to measure against. */
  FIFO,

  /** Deadline slack, priority, caller aging and warm-model affinity. */
  PRIORITY,
}

/**
 * The single authority for compute slots. Two models run together only when their pair was measured
 * on this device.
 */
class SlotArbiter(
  private val clock: MeshClock,
  private val mode: () -> SchedulerMode,
  private val coResident: (ModelKey, ModelKey) -> Boolean,
  private val isWarm: (ModelKey) -> Boolean,
  private val maxRemote: Int = 4,
) {
  inner class Permit internal constructor(internal val request: SlotRequest) {
    private var released = false

    fun release() {
      val granted = synchronized(this@SlotArbiter) {
        if (released) return
        released = true
        active -= this
        pump()
      }
      granted.forEach { it.deliver() }
    }
  }

  private inner class Waiter(val request: SlotRequest, val continuation: CancellableContinuation<Permit>) {
    var permit: Permit? = null

    fun deliver() {
      val granted = permit!!
      continuation.resume(granted) { _, value, _ -> value.release() }
    }
  }

  private val active = mutableListOf<Permit>()
  private val waiting = mutableListOf<Waiter>()
  private var lastCaller: String? = null
  private var consecutive = 0

  suspend fun acquire(request: SlotRequest): Permit = suspendCancellableCoroutine { continuation ->
    val waiter = Waiter(request, continuation)
    val granted = synchronized(this) {
      waiting += waiter
      pump()
    }
    continuation.invokeOnCancellation {
      val next = synchronized(this) { if (waiting.remove(waiter)) pump() else emptyList() }
      next.forEach { it.deliver() }
    }
    granted.forEach { it.deliver() }
  }

  /** Call when a condition outside the arbiter changed, such as the co-residency rules. */
  fun reevaluate() = synchronized(this) { pump() }.forEach { it.deliver() }

  @Synchronized
  fun activeKeys(): List<ModelKey> = active.map { it.request.key }

  @Synchronized
  fun queued(): Int = waiting.size

  private fun pump(): List<Waiter> {
    val granted = mutableListOf<Waiter>()
    while (true) {
      val now = clock.nowMs()
      val ranked = when (mode()) {
        SchedulerMode.FIFO -> waiting.toList()
        SchedulerMode.PRIORITY -> waiting.sortedByDescending { score(it.request, now) }
      }
      // A request may pass a blocked one only if it would not hold that one up further.
      val blocked = mutableListOf<SlotRequest>()
      val next = ranked.firstOrNull { waiter ->
        val ok = fits(waiter.request) && blocked.all { !waiter.request.local || !it.local || together(it, waiter.request) }
        if (!ok) blocked += waiter.request
        ok
      } ?: return granted
      waiting -= next
      next.permit = Permit(next.request).also { active += it }
      consecutive = if (next.request.callerId == lastCaller) consecutive + 1 else 1
      lastCaller = next.request.callerId
      granted += next
    }
  }

  private fun fits(request: SlotRequest): Boolean {
    if (request.slotClass == SlotClass.METADATA_ONLY) return true
    if (!request.local) return active.count { !it.request.local } < maxRemote
    return active.filter { it.request.local && it.request.slotClass != SlotClass.METADATA_ONLY }
      .all { together(it.request, request) }
  }

  private fun together(a: SlotRequest, b: SlotRequest): Boolean = when {
    a.slotClass == SlotClass.HEAVY_COMPUTE && b.slotClass == SlotClass.HEAVY_COMPUTE -> false
    !a.hasWeights || !b.hasWeights -> true
    // Calls into one loaded model run one at a time.
    a.key == b.key -> false
    else -> coResident(a.key, b.key)
  }

  internal fun score(request: SlotRequest, nowMs: Long): Double {
    val base = request.priority.ordinal * 1_000.0
    val aging = (nowMs - request.enqueuedAtMs) / 1_000.0 * AGING_PER_SECOND
    val urgency = request.deadlineMs?.let { deadline ->
      val slackMs = (deadline - nowMs - request.expectedMs).toDouble()
      1_500.0 * (1.0 - slackMs / 30_000.0).coerceIn(0.0, 1.0)
    } ?: 0.0
    val warmth = if (isWarm(request.key)) 300.0 else 0.0
    val fairness = if (request.callerId == lastCaller) -150.0 * consecutive.coerceAtMost(8) else 0.0
    return base + aging + urgency + warmth + fairness
  }

  private companion object {
    /** A background job overtakes fresh interactive work after about 40 seconds. */
    const val AGING_PER_SECOND = 50.0
  }
}
