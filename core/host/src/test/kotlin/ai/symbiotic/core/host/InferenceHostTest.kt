package ai.symbiotic.core.host

import ai.symbiotic.core.contracts.mesh.Admission
import ai.symbiotic.core.contracts.mesh.CancelDisposition
import ai.symbiotic.core.contracts.mesh.Digest
import ai.symbiotic.core.contracts.mesh.ExecutionLocation
import ai.symbiotic.core.contracts.mesh.FailureCode
import ai.symbiotic.core.contracts.mesh.GenerateText
import ai.symbiotic.core.contracts.mesh.GenerateTextInput
import ai.symbiotic.core.contracts.mesh.JobState
import ai.symbiotic.core.contracts.mesh.ModelPin
import ai.symbiotic.core.contracts.mesh.Outcome
import ai.symbiotic.core.contracts.mesh.OverloadScope
import ai.symbiotic.core.contracts.mesh.PrivacyScope
import ai.symbiotic.core.contracts.mesh.RejectionCode
import ai.symbiotic.core.contracts.mesh.TranscribeInput
import ai.symbiotic.core.contracts.mesh.Transcribe
import ai.symbiotic.core.contracts.mesh.orThrow
import ai.symbiotic.core.contracts.mesh.putBytes
import ai.symbiotic.core.host.testing.TestDatabase
import ai.symbiotic.core.spi.BundleFile
import ai.symbiotic.core.spi.BundleManifest
import ai.symbiotic.core.spi.FileRole
import ai.symbiotic.core.spi.PluginResult
import ai.symbiotic.core.spi.ReapablePlugin
import ai.symbiotic.core.spi.RuntimePlugin
import ai.symbiotic.core.spi.SmokeCheck
import ai.symbiotic.core.spi.VerifiedBundle
import java.io.File
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CyclicBarrier
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class InferenceHostTest {
  private val dir = tempDir()
  private val hosts = mutableListOf<InferenceHost>()
  private val databases = mutableListOf<TestDatabase>()
  private val store = FileArtifactStore(dir.resolve("artifacts"))
  private val profiles = DeviceProfiles(null, "test-device")
  private val evidence = CopyOnWriteArrayList<Evidence>()

  @After
  fun tearDown() = runBlocking {
    hosts.forEach { it.stop() }
    databases.forEach { it.close() }
    dir.deleteRecursively()
    Unit
  }

  private fun host(
    vararg plugins: RuntimePlugin,
    config: HostConfig = HostConfig(retryDelayMs = 1, cancelGraceMs = 100),
    inventory: ListInventory = ListInventory(*plugins.map { bundleFor(it.pluginId) }.toTypedArray()),
    database: File = dir.resolve("jobs.db"),
  ): InferenceHost {
    val db = TestDatabase(database).also { databases += it }
    return InferenceHost(
      store, SqlJobJournal(db), plugins.toList(), listOf(inventory), profiles, config = config, evidence = evidence::add, memoryBytes = { 500 },
    )
      .also { hosts += it }
  }

  private fun test(block: suspend kotlinx.coroutines.CoroutineScope.() -> Unit) = runBlocking { withTimeout(20_000, block) }

  @Test
  fun sameWeightsNeedTwoSuccessfulAcceleratorTrialsAndFallBackAfterDriverFailure() = test {
    val gpu = object : ScriptedPlugin("gpu") { override val requiresCalibration = true }
    val bundle = bundleFor("cpu").copy(pluginIds = setOf("gpu", "cpu"))
    val host = host(gpu, ScriptedPlugin("cpu"), inventory = ListInventory(bundle))
    val key = ModelKey("gpu", bundle.digest)
    suspend fun routes() = host.explain(
      GenerateText.id, PrivacyScope.DEVICE_ONLY, listOf(ExecutionLocation.ON_DEVICE),
    ).providers.map { it.plugin.pluginId }

    repeat(2) { index ->
      assertEquals(listOf("cpu"), routes())
      val trial = options("trial-$index").copy(modelPin = ModelPin(bundle.digest, "gpu"))
      assertEquals("gpu", host.submit(GenerateText, prompt("run"), trial).orThrow().await().orThrow().receipt.pluginId)
    }
    assertEquals(listOf("gpu", "cpu"), routes())
    gpu.handler = { _, _, _ -> PluginResult.Failed(FailureCode.WORKER_DIED, "driver stopped", true) }
    val job = host.submit(GenerateText, prompt("run"), options("auto")).orThrow()
    assertEquals("cpu", job.await().orThrow().receipt.pluginId)
    assertEquals(false, profiles.profile(key).usable)
    assertEquals(listOf("cpu"), routes())
    profiles.beginCalibration(key)
    assertTrue(profiles.profile(key).operations.isEmpty())
    assertEquals(listOf("cpu"), routes())
  }

  @Test
  fun retryOfTheSameFailedJobPreservesAttemptNumbersAndCommitsOnlyOnce() = test {
    val plugin = ScriptedPlugin("a", handler = { _, _, _ ->
      PluginResult.Failed(FailureCode.PEER_DISCONNECTED, "lost link", false)
    })
    val host = host(plugin)
    suspend fun submit() = host.submit(GenerateText, prompt("go"), options("same")).orThrow()
    val failed = submit()
    assertTrue(failed.await() is Outcome.Failed)
    plugin.handler = { _, _, _ -> text("ok") }
    val receipt = submit().await().orThrow().receipt
    assertEquals(failed.id, receipt.jobId)
    assertEquals(2, receipt.attempt)
    assertEquals(receipt, submit().await().orThrow().receipt)
    assertEquals(1, host.milestones(failed.id).count { it.state == JobState.COMPLETED })
  }

  @Test
  fun aRequestRunsAndLeavesAnOrderedTrailAndAReceipt() = test {
    val plugin = ScriptedPlugin("a", handler = { p, emit, _ ->
      p.forEach { emit(it.toString()) }
      text(p.reversed())
    })
    val job = host(plugin).submit(GenerateText, prompt("abc"), options("k")).orThrow()
    val done = job.await().orThrow()
    assertEquals("cba", done.value.text)
    assertEquals("a", done.receipt.pluginId)
    assertEquals(bundleFor("a").digest, done.receipt.bundleDigest)
    assertEquals(listOf("a", "b", "c"), job.deltas().toList())
    assertEquals(
      listOf(JobState.ACCEPTED, JobState.READY, JobState.RESERVED, JobState.RUNNING, JobState.COMPLETED),
      job.milestones().toList().map { it.state },
    )
  }

  @Test
  fun aRepeatedKeyAttachesAndADifferentPayloadConflicts() = test {
    val gate = CompletableDeferred<Unit>()
    val plugin = ScriptedPlugin("a", handler = { p, _, _ -> gate.await(); text(p) })
    val host = host(plugin)
    val first = host.submit(GenerateText, prompt("x"), options("k")).orThrow()
    val second = host.submit(GenerateText, prompt("x"), options("k")) as Admission.Accepted
    assertTrue(second.attached)
    assertEquals(first.id, second.handle.id)
    val conflict = host.submit(GenerateText, prompt("y"), options("k")) as Admission.Rejected
    assertEquals(RejectionCode.IDEMPOTENCY_CONFLICT, conflict.code)
    gate.complete(Unit)
    first.await()
    val third = host.submit(GenerateText, prompt("x"), options("k")) as Admission.Accepted
    assertTrue(third.attached)
    assertEquals("x", third.handle.await().orThrow().value.text)
    assertEquals(1, plugin.runs.get())
  }

  @Test
  fun aFullQueueReportsOverloadAndCancellationStillWorks() = test {
    val plugin = ScriptedPlugin("a", handler = { _, _, signal ->
      while (!signal.isCancelled) delay(2)
      PluginResult.Cancelled(CancelDisposition.STOPPED_CLEANLY)
    })
    val host = host(plugin, config = HostConfig(maxPendingPerCaller = 3, maxPending = 4))
    val jobs = (1..3).map { host.submit(GenerateText, prompt("$it"), options("$it")).orThrow() }
    val overloaded = host.submit(GenerateText, prompt("4"), options("4")) as Admission.Overloaded
    assertEquals(OverloadScope.CALLER_COUNT, overloaded.scope)
    host.submit(GenerateText, prompt("5"), options("5", caller = "other")).orThrow().also { it.cancel() }
    jobs.forEach { it.cancel() }
    jobs.forEach { assertEquals(Outcome.Cancelled(CancelDisposition.STOPPED_CLEANLY), it.await()) }
    // Only the first ever reached the engine. The rest held nothing while queued.
    assertTrue(plugin.runs.get() <= 2)
    assertEquals(1, plugin.maxConcurrent)
    host.submit(GenerateText, prompt("6"), options("6")).orThrow().cancel()
  }

  @Test
  fun inputsAreLimitedBySizeAsWellAsCount() = test {
    val gate = CompletableDeferred<Unit>()
    val plugin = ScriptedPlugin("a", handler = { p, _, _ -> gate.await(); text(p) })
    val host = host(plugin, config = HostConfig(maxInlineInputBytes = 2_000, maxPendingBytesPerCaller = 3_000, maxPendingBytes = 4_500))
    assertTrue(host.submit(GenerateText, prompt("x".repeat(2_500)), options("huge")) is Admission.Rejected)
    val job = host.submit(GenerateText, prompt("x".repeat(1_600)), options("1")).orThrow()
    val mine = host.submit(GenerateText, prompt("y".repeat(1_600)), options("2")) as Admission.Overloaded
    assertEquals(OverloadScope.CALLER_BYTES, mine.scope)
    host.submit(GenerateText, prompt("x".repeat(1_600)), options("3", caller = "b")).orThrow()
    val all = host.submit(GenerateText, prompt("x".repeat(1_600)), options("4", caller = "c")) as Admission.Overloaded
    assertEquals(OverloadScope.GLOBAL_BYTES, all.scope)
    gate.complete(Unit)
    job.await().orThrow()
  }

  @Test
  fun heavyWorkNeverOverlapsAndModelsSwapWithoutARestart() = test {
    val a = ScriptedPlugin("a")
    val b = ScriptedPlugin("b")
    val host = host(a, b)
    suspend fun run(plugin: String, key: String) = host.submit(
      GenerateText, prompt(key), options(key).copy(modelPin = ModelPin(bundleFor(plugin).digest)),
    ).orThrow().await().orThrow()
    assertEquals("a:1", run("a", "1").value.text)
    assertEquals("b:2", run("b", "2").value.text)
    assertEquals("a:3", run("a", "3").value.text)
    assertTrue(run("a", "4").receipt.warmStart)
    assertEquals(2, a.loads.get())
    assertEquals(1, a.unloads.get())
    assertEquals(setOf(ModelKey("a", bundleFor("a").digest)), host.residentModels())
  }

  @Test
  fun measuredPairsMayStayResidentUntilPressure() = test {
    val a = ScriptedPlugin("a")
    val b = ScriptedPlugin("b")
    val host = host(a, b)
    val keyA = ModelKey("a", bundleFor("a").digest)
    val keyB = ModelKey("b", bundleFor("b").digest)
    profiles.allowCoResidency(CoResidentPair(keyA, keyB, 200))
    for ((i, k) in listOf(keyA, keyB, keyA).withIndex()) {
      host.submit(GenerateText, prompt("p"), options("$i").copy(modelPin = ModelPin(k.bundleDigest))).orThrow().await().orThrow()
    }
    assertEquals(1, a.loads.get())
    host.onPressure(Pressure.CRITICAL)
    while (host.residentModels().isNotEmpty()) delay(2)
    for ((i, k) in listOf(keyA, keyB).withIndex()) {
      host.submit(GenerateText, prompt("q"), options("q$i").copy(modelPin = ModelPin(k.bundleDigest))).orThrow().await().orThrow()
    }
    assertEquals(setOf(keyB), host.residentModels())
  }

  /** A bundle whose smoke check wants [answer]. */
  private fun checked(name: String, answer: String): VerifiedBundle {
    val manifest = BundleManifest(
      id = name, version = "1", family = "test", operations = setOf(GenerateText.id), pluginIds = setOf(name),
      files = listOf(BundleFile(FileRole.WEIGHTS, "w", Digest.of(name), 1, "https://example.invalid/w")),
      license = "test", sourceRevision = "1", quantization = "none", maxContextTokens = 512, estimatedFootprintBytes = 100,
      smokeCheck = SmokeCheck("check", answer),
    )
    return bundleFor(name).copy(manifest = manifest)
  }

  @Test
  fun aPairIsAllowedOnlyAfterBothAnswerWhileLoadedTogether() = test {
    val meeting = CyclicBarrier(2)
    var together = false
    val both: TextHandler = { _, _, _ ->
      // The first load checks each model alone. During the trial each waits for the other.
      if (together) withContext(Dispatchers.IO) { meeting.await(5, TimeUnit.SECONDS) }
      text("yes")
    }
    val a = ScriptedPlugin("a", handler = both)
    val b = ScriptedPlugin("b", handler = both)
    val bundles = listOf(checked("a", "yes"), checked("b", "yes"))
    val host = host(a, b, inventory = ListInventory(*bundles.toTypedArray()))
    bundles.forEach { host.activate(GenerateText.id, it.digest).getOrThrow() }
    together = true
    val pair = host.measurePair(GenerateText.id, bundles[0].digest, bundles[1].digest).getOrThrow()
    assertEquals(500, pair.measuredPeakBytes)
    assertEquals(2, host.residentModels().size)
    assertTrue(profiles.coResident(pair.a, pair.b))
  }

  @Test
  fun aPairThatFailsItsTrialStaysForbidden() = test {
    val a = ScriptedPlugin("a", handler = { _, _, _ -> text("yes") })
    val b = ScriptedPlugin("b", handler = { _, _, _ -> text("no") })
    val bundles = listOf(checked("a", "yes"), checked("b", "yes"))
    val host = host(a, b, inventory = ListInventory(*bundles.toTypedArray()))
    assertTrue(host.measurePair(GenerateText.id, bundles[0].digest, bundles[1].digest).isFailure)
    assertFalse(profiles.coResident(ModelKey("a", bundles[0].digest), ModelKey("b", bundles[1].digest)))
    assertEquals(emptySet<ModelKey>(), host.residentModels())
    host.submit(GenerateText, prompt("x"), options("k")).orThrow().await().orThrow()
  }

  @Test
  fun identicalWeightsCanBeOfferedByDifferentRuntimes() = test {
    val local = bundleFor("phone")
    val remote = local.copy(pluginIds = setOf("mac"))
    val host = host(
      ScriptedPlugin("phone"), ScriptedPlugin("mac", ExecutionLocation.PAIRED_MAC),
      inventory = ListInventory(local, remote, remote),
    )
    val route = host.explain(GenerateText.id, PrivacyScope.PAIRED_PEER_ALLOWED, listOf(ExecutionLocation.PAIRED_MAC))
    assertEquals("mac", route.providers.single().key.pluginId)
    assertTrue(host.explain(GenerateText.id, PrivacyScope.DEVICE_ONLY, listOf(ExecutionLocation.PAIRED_MAC)).providers.isEmpty())
  }

  @Test
  fun estimatesUseOnlyMeasuredTimesAndIncludeColdLoadForDeadlines() = test {
    val host = host(ScriptedPlugin("phone"))
    val key = ModelKey("phone", bundleFor("phone").digest)
    suspend fun estimate() = host.explain(
      GenerateText.id, PrivacyScope.DEVICE_ONLY, listOf(ExecutionLocation.ON_DEVICE),
    ).providers.single().estimate
    assertNull(estimate().totalMs)
    profiles.recordLoad(key, 60_000)
    for (ms in listOf(100L, 400L, 200L)) profiles.recordRun(key, GenerateText.id, ms, null, null)
    assertEquals(ExecutionEstimate(false, 60_000, 200, 3), estimate())
    val deadline = options("short").copy(deadlineMs = System.currentTimeMillis() + 10_000)
    val result = host.submit(GenerateText, prompt("hi"), deadline).orThrow().await()
    assertTrue(result is Outcome.Failed && result.message.contains("deadline"))
    host.submit(GenerateText, prompt("hi"), options("load")).orThrow().await().orThrow()
    val warm = estimate()
    assertTrue(warm.warm)
    assertEquals(0L, warm.loadMs)
    assertEquals(warm.runMs, warm.totalMs)
    assertEquals(4, warm.runSamples)
  }

  @Test
  fun theMacTakesAStageThePhoneIsTooSlowFor() = test {
    val phone = ScriptedPlugin("phone")
    val mac = ScriptedPlugin("mac", ExecutionLocation.PAIRED_MAC)
    val host = host(phone, mac)
    val key = ModelKey("phone", bundleFor("phone").digest)
    val shared = options("k").copy(
      allowedLocations = listOf(ExecutionLocation.ON_DEVICE, ExecutionLocation.PAIRED_MAC),
      inlineScope = PrivacyScope.PAIRED_PEER_ALLOWED,
      deadlineMs = System.currentTimeMillis() + 10_000,
    )
    profiles.recordRun(key, GenerateText.id, totalMs = 60_000, firstDeltaMs = null, memoryBytes = null)
    val receipt = host.submit(GenerateText, prompt("x"), shared).orThrow().await().orThrow().receipt
    assertEquals(ExecutionLocation.PAIRED_MAC, receipt.location)
    assertTrue(receipt.placementReason, "deadline" in receipt.placementReason)
    // The same deadline never sends private data away. The job fails instead.
    val private = shared.copy(idempotencyKey = "p", inlineScope = PrivacyScope.DEVICE_ONLY)
    assertTrue(host.submit(GenerateText, prompt("x"), private).orThrow().await() is Outcome.Failed)
    assertEquals(1, mac.runs.get())
  }

  @Test
  fun everyEndingLeavesEvidenceWithoutContent() = test {
    val started = CompletableDeferred<Unit>()
    val plugin = ScriptedPlugin("a", handler = { prompt, _, signal ->
      when (prompt) {
        "fail" -> PluginResult.Failed(FailureCode.EXECUTION_FAILED, "secret words", transient = false)
        "wait" -> {
          started.complete(Unit)
          while (!signal.isCancelled) delay(1)
          PluginResult.Cancelled(CancelDisposition.STOPPED_CLEANLY)
        }
        else -> text("secret words")
      }
    })
    val host = host(plugin)
    host.submit(GenerateText, prompt("ok"), options("1")).orThrow().await()
    host.submit(GenerateText, prompt("fail"), options("2")).orThrow().await()
    val waiting = host.submit(GenerateText, prompt("wait"), options("3")).orThrow()
    started.await()
    waiting.cancel()
    waiting.await()
    val jobs = evidence.map { it as Evidence.JobEnded }
    assertEquals(listOf(JobState.COMPLETED, JobState.FAILED, JobState.CANCELLED), jobs.map { it.state })
    assertEquals(FailureCode.EXECUTION_FAILED, jobs[1].failure)
    assertEquals(CancelDisposition.STOPPED_CLEANLY, jobs[2].disposition)
    assertTrue(jobs[2].cancelLatencyMs!! >= 0)
    assertFalse("secret" in Json.encodeToString(jobs))
  }

  @Test
  fun anUnavailablePinFailsInsteadOfSubstituting() = test {
    val plugin = ScriptedPlugin("a")
    val outcome = host(plugin).submit(
      GenerateText, prompt("x"), options("k").copy(modelPin = ModelPin(bundleFor("missing").digest)),
    ).orThrow().await() as Outcome.Failed
    assertEquals(FailureCode.PIN_UNAVAILABLE, outcome.code)
    assertEquals(0, plugin.runs.get())
  }

  @Test
  fun privateDataNeverReachesARemoteProviderEvenWhenPinned() = test {
    val mac = ScriptedPlugin("mac", ExecutionLocation.PAIRED_MAC)
    val host = host(mac)
    val pin = ModelPin(bundleFor("mac").digest)
    val both = listOf(ExecutionLocation.ON_DEVICE, ExecutionLocation.PAIRED_MAC)
    val refused = host.submit(
      GenerateText, prompt("x"), options("1").copy(modelPin = pin, allowedLocations = both),
    ).orThrow().await() as Outcome.Failed
    assertEquals(FailureCode.PIN_UNAVAILABLE, refused.code)
    val rejected = host.submit(
      GenerateText, prompt("x"), options("2").copy(allowedLocations = listOf(ExecutionLocation.PAIRED_MAC)),
    ) as Admission.Rejected
    assertEquals(RejectionCode.PRIVACY_VIOLATION, rejected.code)
    assertEquals(0, mac.runs.get())
    val allowed = host.submit(
      GenerateText, prompt("x"),
      options("3").copy(allowedLocations = both, inlineScope = PrivacyScope.PAIRED_PEER_ALLOWED),
    ).orThrow().await().orThrow()
    assertEquals(ExecutionLocation.PAIRED_MAC, allowed.receipt.location)
    assertTrue(allowed.receipt.placementReason.startsWith("local constraint"))
  }

  @Test
  fun theMacIsUsedOnlyWhenThePhoneCannot() = test {
    val phone = ScriptedPlugin("phone")
    val mac = ScriptedPlugin("mac", ExecutionLocation.PAIRED_MAC)
    val receipt = host(phone, mac).submit(
      GenerateText, prompt("x"),
      options("k").copy(
        allowedLocations = listOf(ExecutionLocation.PAIRED_MAC, ExecutionLocation.ON_DEVICE),
        inlineScope = PrivacyScope.PAIRED_PEER_ALLOWED,
      ),
    ).orThrow().await().orThrow().receipt
    assertEquals("phone", receipt.pluginId)
  }

  @Test
  fun aTransientFailureRetriesAndDropsTheFailedAttemptsTokens() = test {
    val tries = AtomicInteger()
    val plugin = ScriptedPlugin("a", handler = { _, emit, _ ->
      emit("try${tries.incrementAndGet()}")
      if (tries.get() < 3) PluginResult.Failed(FailureCode.EXECUTION_FAILED, "busy", transient = true) else text("ok")
    })
    val job = host(plugin).submit(GenerateText, prompt("x"), options("k")).orThrow()
    assertEquals(3, job.await().orThrow().receipt.attempt)
    assertEquals(listOf("try3"), job.deltas().toList())
  }

  @Test
  fun aPermanentFailureFallsBackToAnotherEligibleProvider() = test {
    val broken = ScriptedPlugin("a", handler = { _, _, _ -> error("bad operator") })
    val good = ScriptedPlugin("b")
    profiles.setDefault(GenerateText.id, bundleFor("a").digest)
    val receipt = host(broken, good).submit(GenerateText, prompt("x"), options("k")).orThrow().await().orThrow().receipt
    assertEquals("b", receipt.pluginId)
    assertEquals(2, receipt.attempt)
  }

  @Test
  fun aPassedDeadlineExpiresAndStopsTheEngine() = test {
    val stopped = CompletableDeferred<Unit>()
    val plugin = ScriptedPlugin("a", handler = { _, _, signal ->
      while (!signal.isCancelled) delay(2)
      stopped.complete(Unit)
      PluginResult.Cancelled(CancelDisposition.STOPPED_CLEANLY)
    })
    val job = host(plugin).submit(
      GenerateText, prompt("x"), options("k").copy(deadlineMs = System.currentTimeMillis() + 200),
    ).orThrow()
    assertEquals(Outcome.Expired, job.await())
    stopped.await()
  }

  @Test
  fun aStuckInProcessEngineKeepsItsSlotUntilItReturns() = test {
    val release = CompletableDeferred<Unit>()
    val stuck = ScriptedPlugin("a", handler = { p, emit, _ ->
      if (p == "stuck") {
        release.await()
        emit("late")
      }
      text(p)
    })
    val host = host(stuck)
    val job = host.submit(GenerateText, prompt("stuck"), options("1")).orThrow()
    job.milestones().first { it.state == JobState.RUNNING }
    job.cancel()
    assertEquals(Outcome.Cancelled(CancelDisposition.UNACKNOWLEDGED_NEEDS_REAP), job.await())
    val next = host.submit(GenerateText, prompt("next"), options("2")).orThrow()
    val waiting = async { next.await() }
    delay(100)
    assertFalse(waiting.isCompleted)
    release.complete(Unit)
    assertEquals("next", waiting.await().orThrow().value.text)
    assertEquals(emptyList<String>(), job.deltas().toList())
    assertEquals(1, stuck.maxConcurrent)
  }

  @Test
  fun aStuckWorkerProcessIsReapedAndItsModelReloaded() = test {
    val reaps = AtomicInteger()
    val never = CompletableDeferred<Unit>()
    val plugin = object : ScriptedPlugin("a", handler = { p, _, _ -> if (p == "stuck") never.await(); text(p) }), ReapablePlugin {
      override suspend fun reap() {
        reaps.incrementAndGet()
      }
    }
    val host = host(plugin)
    val job = host.submit(GenerateText, prompt("stuck"), options("1")).orThrow()
    job.milestones().first { it.state == JobState.RUNNING }
    job.cancel()
    assertEquals(Outcome.Cancelled(CancelDisposition.UNACKNOWLEDGED_NEEDS_REAP), job.await())
    assertEquals(1, reaps.get())
    assertEquals("ok", host.submit(GenerateText, prompt("ok"), options("2")).orThrow().await().orThrow().value.text)
    assertEquals(2, plugin.loads.get())
    assertEquals("A dead worker's model must not be unloaded", 0, plugin.unloads.get())
  }

  @Test
  fun structuredOutputIsValidatedBeforeItIsCommitted() = test {
    val schema = Json.parseToJsonElement(
      """{"type":"object","required":["script"],"properties":{"script":{"type":"string"}},"additionalProperties":false}""",
    ).jsonObject
    val plugin = ScriptedPlugin("a", handler = { _, _, _ -> text("not json") })
    val input = GenerateTextInput(prompt("x").messages, schema = schema)
    val outcome = host(plugin).submit(GenerateText, input, options("k")).orThrow().await() as Outcome.Failed
    assertEquals(FailureCode.INVALID_OUTPUT, outcome.code)
  }

  @Test
  fun committedWorkSurvivesARestartAndUnfinishedWorkResumes() = test {
    val db = dir.resolve("restart.db")
    val before = TestDatabase(db)
    val journal = SqlJobJournal(before)
    val started = CompletableDeferred<Unit>()
    val first = ScriptedPlugin("a", handler = { p, _, _ ->
      if (p == "slow") {
        started.complete(Unit)
        CompletableDeferred<Unit>().await()
      }
      text(p)
    })
    val dying = InferenceHost(store, journal, listOf(first), listOf(ListInventory(bundleFor("a"))), profiles)
    val done = dying.submit(GenerateText, prompt("fast"), options("fast")).orThrow().await().orThrow()
    val slow = dying.submit(GenerateText, prompt("slow"), options("slow")).orThrow()
    started.await()
    assertNull("Finished prompts are not kept", journal.get(done.receipt.jobId)!!.inputJson)

    // The first host is abandoned here without a shutdown, as in a killed process.
    val second = ScriptedPlugin("a")
    val revived = host(second, database = db)
    revived.start()
    val replay = revived.submit(GenerateText, prompt("fast"), options("fast")) as Admission.Accepted
    assertTrue(replay.attached)
    assertEquals(done.receipt, replay.handle.await().orThrow().receipt)
    val resumed = revived.submit(GenerateText, prompt("slow"), options("slow")) as Admission.Accepted
    assertTrue(resumed.attached)
    assertEquals(slow.id, resumed.handle.id)
    assertEquals("a:slow", resumed.handle.await().orThrow().value.text)
    assertEquals("Only the unfinished job ran again", 1, second.runs.get())
    before.close()
  }

  @Test
  fun anAlteredArtifactHandleIsRefused() = test {
    val audio = store.putBytes(byteArrayOf(1, 2), "audio/wav", PrivacyScope.DEVICE_ONLY, "test")
    val forged = audio.copy(privacyScope = PrivacyScope.PAIRED_PEER_ALLOWED)
    val result = host(ScriptedPlugin("a")).submit(Transcribe, TranscribeInput(forged), options("k")) as Admission.Rejected
    assertEquals(RejectionCode.UNKNOWN_ARTIFACT, result.code)
  }

  @Test
  fun aDefaultChangesOnlyAfterItsSmokeCheckPasses() = test {
    val good = ScriptedPlugin("a")
    val bad = ScriptedPlugin("b", handler = { _, _, _ -> text("nonsense") })
    val manifest = ai.symbiotic.core.host.install.StarterCatalog.qwen25Gguf.copy(pluginIds = setOf("b"))
    val inventory = ListInventory(bundleFor("a"), bundleFor("b").copy(manifest = manifest))
    val host = host(good, bad, inventory = inventory)
    host.activate(GenerateText.id, bundleFor("a").digest).getOrThrow()
    val failed = host.activate(GenerateText.id, bundleFor("b").digest)
    assertTrue(failed.exceptionOrNull()!!.message!!.contains("nonsense"))
    assertEquals(bundleFor("a").digest, profiles.defaultFor(GenerateText.id))
    assertEquals("a", host.submit(GenerateText, prompt("x"), options("k")).orThrow().await().orThrow().receipt.pluginId)
  }

  @Test
  fun removingABundleWaitsForItsRunningWork() = test {
    val gate = CompletableDeferred<Unit>()
    val plugin = ScriptedPlugin("a", handler = { p, _, _ -> gate.await(); text(p) })
    val host = host(plugin)
    val job = host.submit(GenerateText, prompt("x"), options("k")).orThrow()
    job.milestones().first { it.state == JobState.RUNNING }
    val removal = async { host.removeBundle(bundleFor("a").digest) }
    delay(50)
    assertFalse(removal.isCompleted)
    gate.complete(Unit)
    assertEquals("x", job.await().orThrow().value.text)
    removal.await()
    assertEquals(1, plugin.unloads.get())
  }
}
