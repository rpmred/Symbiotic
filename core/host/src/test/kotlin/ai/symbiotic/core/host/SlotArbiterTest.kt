package ai.symbiotic.core.host

import ai.symbiotic.core.contracts.mesh.Digest
import ai.symbiotic.core.contracts.mesh.JobPriority
import ai.symbiotic.core.contracts.mesh.SlotClass
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Test

class SlotArbiterTest {
  private var now = 0L
  private var mode = SchedulerMode.PRIORITY
  private var warm: ModelKey? = null
  private val arbiter = SlotArbiter({ now }, { mode }, { _, _ -> false }, { it == warm })
  private val order = mutableListOf<String>()

  private fun key(name: String) = ModelKey("plugin", Digest.of(name))

  private fun request(caller: String, priority: JobPriority, deadlineMs: Long? = null, model: String = "m") = SlotRequest(
    key(model), SlotClass.HEAVY_COMPUTE, local = true, hasWeights = true, caller, priority, deadlineMs, expectedMs = 1_000, enqueuedAtMs = now,
  )

  /** Queues work behind a running job, then lets it all run and returns the order. */
  private fun orderOf(queue: CoroutineScope.() -> Unit): List<String> {
    runBlocking {
      val running = arbiter.acquire(request("first", JobPriority.INTERACTIVE))
      queue()
      running.release()
    }
    return order
  }

  private fun CoroutineScope.enqueue(name: String, request: SlotRequest) {
    launch(start = CoroutineStart.UNDISPATCHED) {
      val permit = arbiter.acquire(request)
      order += name
      permit.release()
    }
  }

  @Test
  fun interactiveWorkPassesBackgroundWork() = assertEquals(
    listOf("interactive", "background"),
    orderOf {
      enqueue("background", request("a", JobPriority.BACKGROUND))
      enqueue("interactive", request("b", JobPriority.INTERACTIVE))
    },
  )

  @Test
  fun firstComeFirstServedKeepsTheOrder() {
    mode = SchedulerMode.FIFO
    assertEquals(
      listOf("background", "interactive"),
      orderOf {
        enqueue("background", request("a", JobPriority.BACKGROUND))
        enqueue("interactive", request("b", JobPriority.INTERACTIVE))
      },
    )
  }

  @Test
  fun aNearDeadlineGoesFirst() = assertEquals(
    listOf("urgent", "relaxed"),
    orderOf {
      enqueue("relaxed", request("a", JobPriority.INTERACTIVE, deadlineMs = 600_000))
      enqueue("urgent", request("b", JobPriority.INTERACTIVE, deadlineMs = 2_000))
    },
  )

  @Test
  fun waitingLongEnoughBeatsAHigherPriority() = assertEquals(
    listOf("background", "interactive"),
    orderOf {
      enqueue("background", request("a", JobPriority.BACKGROUND))
      now = 120_000
      enqueue("interactive", request("b", JobPriority.INTERACTIVE))
    },
  )

  @Test
  fun oneCallerCannotKeepTheSlotToItself() = assertEquals(
    listOf("quiet", "busy 1", "busy 2"),
    orderOf {
      enqueue("busy 1", request("first", JobPriority.INTERACTIVE))
      enqueue("busy 2", request("first", JobPriority.INTERACTIVE))
      enqueue("quiet", request("other", JobPriority.INTERACTIVE))
    },
  )

  @Test
  fun aLoadedModelIsPreferredWhenNothingElseDiffers() {
    warm = key("loaded")
    assertEquals(
      listOf("loaded", "cold"),
      orderOf {
        enqueue("cold", request("a", JobPriority.INTERACTIVE, model = "cold"))
        enqueue("loaded", request("b", JobPriority.INTERACTIVE, model = "loaded"))
      },
    )
  }
}
