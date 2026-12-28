package ai.symbiotic.app

import ai.symbiotic.core.contracts.mesh.Admission
import ai.symbiotic.core.contracts.mesh.CancelDisposition
import ai.symbiotic.core.contracts.mesh.ChatMessage
import ai.symbiotic.core.contracts.mesh.ChatRole
import ai.symbiotic.core.contracts.mesh.ConversationConfig
import ai.symbiotic.core.contracts.mesh.ConversationInput
import ai.symbiotic.core.contracts.mesh.ConversationOutput
import ai.symbiotic.core.contracts.mesh.Digest
import ai.symbiotic.core.contracts.mesh.ExecutionLocation
import ai.symbiotic.core.contracts.mesh.GenerateText
import ai.symbiotic.core.contracts.mesh.GenerateTextInput
import ai.symbiotic.core.contracts.mesh.GenerateTextOutput
import ai.symbiotic.core.contracts.mesh.JobHandle
import ai.symbiotic.core.contracts.mesh.ModelPin
import ai.symbiotic.core.contracts.mesh.Outcome
import ai.symbiotic.core.contracts.mesh.Packet
import ai.symbiotic.core.contracts.mesh.PrivacyScope
import ai.symbiotic.core.contracts.mesh.Receipt
import ai.symbiotic.core.contracts.mesh.RequestOptions
import ai.symbiotic.core.contracts.mesh.Sampling
import ai.symbiotic.core.contracts.mesh.SessionAdmission
import ai.symbiotic.core.contracts.mesh.SessionOptions
import ai.symbiotic.core.contracts.mesh.Synthesize
import ai.symbiotic.core.contracts.mesh.SynthesizeInput
import ai.symbiotic.core.contracts.mesh.Transcribe
import ai.symbiotic.core.contracts.mesh.TranscribeInput
import ai.symbiotic.core.contracts.mesh.VoiceConversation
import ai.symbiotic.core.contracts.mesh.orThrow
import ai.symbiotic.core.domain.DispatchResult
import ai.symbiotic.core.host.install.InstallPhase
import ai.symbiotic.core.host.install.StarterCatalog
import ai.symbiotic.core.peer.PairingCode
import ai.symbiotic.core.spi.BundleManifest
import ai.symbiotic.feature.notebook.NotebookAnswer
import ai.xybrid.Xybrid
import android.app.ActivityManager
import android.content.ComponentCallbacks2
import android.os.Process
import android.os.SystemClock
import android.util.Log
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import java.io.File
import java.util.UUID
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.FixMethodOrder
import org.junit.Test
import org.junit.runner.RunWith
import org.junit.runners.MethodSorters

/**
 * The acceptance gates, run with real models. Start from a clean installation on Wi-Fi, because the
 * tests run in name order and the first one watches the application install its own first model.
 */
@RunWith(AndroidJUnit4::class)
@FixMethodOrder(MethodSorters.NAME_ASCENDING)
class DeviceGateTest {
  private val app: SymbioticApplication = ApplicationProvider.getApplicationContext()
  private val container get() = app.container
  private val host get() = container.host
  private val modelA = StarterCatalog.qwen3LiteRt
  private val modelB = StarterCatalog.qwen25Gguf

  /** With `-e stoppedAt BYTES`, the script already stopped the application during this download. */
  @Test
  fun gate2a_firstLaunchInstallsAModel() = gate(20) {
    InstrumentationRegistry.getArguments().getString("stoppedAt")?.toLong()?.let { before ->
      val resumed = container.installer.status.first { all -> all.values.any { it.phase == InstallPhase.DOWNLOADING && it.doneBytes > 0 } }
        .values.maxOf { it.doneBytes }
      note("stopped at $before bytes, resumed at $resumed")
      assertTrue("$resumed < $before", resumed >= before)
    }
    while (container.installer.bundles().none { GenerateText.id in it.operations }) {
      container.installer.status.value.values.forEach { note("install ${it.phase} ${it.doneBytes}/${it.totalBytes} ${it.problem.orEmpty()}") }
      delay(5.seconds)
    }
  }

  @Test
  fun gate2b_interruptedDownloadResumes() = gate(20) {
    val digest = modelB.digest
    val installer = container.installer
    if (installer.bundles().any { it.digest == digest }) host.removeBundle(digest)
    val install = launch { runCatching { installer.ensureInstalled(digest) } }
    val stoppedAt = installer.status.first { (it[digest]?.doneBytes ?: 0) > modelB.downloadBytes / 20 }.getValue(digest).doneBytes
    install.cancelAndJoin()
    val again = launch { installer.ensureInstalled(digest) }
    val resumedAt = installer.status.first { (it[digest]?.doneBytes ?: 0) > 0 }.getValue(digest).doneBytes
    again.join()
    note("stopped at $stoppedAt, resumed at $resumedAt")
    assertTrue(resumedAt >= stoppedAt)
    assertTrue(installer.bundles().any { it.digest == digest })
  }

  /** Gate 1 needs a model, so it runs once gate 2 has installed one. */
  @Test
  fun gate2c_gate1_theHostBoundsAndDeduplicatesWork() = gate(10) {
    install(modelB)
    val input = GenerateTextInput(listOf(ChatMessage(ChatRole.USER, "Write a very long story.")), maxOutputTokens = 1_000)
    val options = RequestOptions("gate-1", UUID.randomUUID().toString(), modelPin = ModelPin(modelB.digest))
    val first = host.submit(GenerateText, input, options) as Admission.Accepted
    val again = host.submit(GenerateText, input, options) as Admission.Accepted
    assertTrue(again.attached)
    assertEquals(first.handle.id, again.handle.id)

    val accepted = mutableListOf(first.handle)
    var refusal: Admission<*, *>? = null
    while (refusal == null) {
      val next = host.submit(GenerateText, input, options.copy(idempotencyKey = UUID.randomUUID().toString()))
      if (next is Admission.Accepted) accepted += next.handle else refusal = next
    }
    note("refused after ${accepted.size} jobs: $refusal")
    assertTrue("$refusal", refusal is Admission.Overloaded)
    accepted.asReversed().forEach { it.cancel() }
    accepted.forEach { assertTrue(it.await() is Outcome.Cancelled) }
  }

  @Test
  fun gate3_enginesSwitchThereAndBackOffline() = gate(10) {
    install(modelA)
    install(modelB)
    shell("cmd connectivity airplane-mode enable")
    try {
      withTimeout(30.seconds) { while (container.device.downloadProblem() != "Waiting for a network") delay(200) }
      val questions = listOf(
        Triple(modelA, "What is the capital of France?", "paris"),
        Triple(modelB, "What is the capital of Italy?", "rome"),
        Triple(modelA, "What is the capital of Japan?", "tokyo"),
      )
      for ((model, question, answer) in questions) {
        val (text, receipt) = ask(model, question)
        assertTrue(text, answer in text.lowercase())
        assertEquals(ExecutionLocation.ON_DEVICE, receipt.location)
        assertEquals(model.pluginIds.single(), receipt.pluginId)
        assertNotNull(receipt.firstDeltaMs)
      }
    } finally {
      shell("cmd connectivity airplane-mode disable")
      withTimeout(60.seconds) { while (container.device.downloadProblem() == "Waiting for a network") delay(500) }
    }
  }

  @Test
  fun gate4a_modelsSwitchThereAndBack() = gate(10) {
    install(modelA)
    install(modelB)
    for (model in listOf(modelA, modelB, modelA)) {
      host.activate(GenerateText.id, model.digest).getOrThrow()
      val (_, receipt) = ask(null, "Name one colour.")
      assertEquals(model.digest, receipt.bundleDigest)
    }
    // Changing the default does not disturb a job that is already running on the old one.
    val running = submit(modelA, "Write a short story about a lighthouse keeper.", maxTokens = 80)
    running.deltas().first()
    host.activate(GenerateText.id, modelB.digest).getOrThrow()
    assertEquals(modelA.digest, running.await().orThrow().receipt.bundleDigest)
    assertEquals(modelB.digest, ask(null, "Name one colour.").second.bundleDigest)
  }

  @Test
  fun gate4d_aMissingPinnedModelFailsVisibly() = gate(2) {
    val options = RequestOptions("gate-test", UUID.randomUUID().toString(), modelPin = ModelPin(Digest.of("no such model")))
    val input = GenerateTextInput(listOf(ChatMessage(ChatRole.USER, "Say hello.")))
    val problem = runCatching { host.submit(GenerateText, input, options).orThrow().await().orThrow() }.exceptionOrNull()
    note("missing pin: ${problem?.message}")
    assertNotNull(problem)
  }

  @Test
  fun gate4b_cancelStopsTheEngineAndTheNextJobRuns() = gate(10) {
    for (model in listOf(modelA, modelB)) {
      install(model)
      val job = submit(model, "Write a very long story about a lighthouse keeper.", maxTokens = 1_000)
      job.deltas().first()
      val start = SystemClock.elapsedRealtime()
      job.cancel()
      val outcome = job.await()
      note("${model.id} cancelled in ${SystemClock.elapsedRealtime() - start} ms: $outcome")
      assertTrue("$outcome", outcome is Outcome.Cancelled)
      if (model == modelB) assertEquals(CancelDisposition.STOPPED_CLEANLY, (outcome as Outcome.Cancelled).disposition)
      ask(model, "Say hello.")
    }
  }

  @Test
  fun gate4c_aDeadWorkerDoesNotTakeTheApplicationDown() = gate(5) {
    install(modelA)
    val job = submit(modelA, "Write a very long story about a lighthouse keeper.", maxTokens = 300)
    job.deltas().first()
    val worker = app.getSystemService(ActivityManager::class.java).runningAppProcesses.first { it.processName.endsWith(":inference") }
    Process.killProcess(worker.pid)
    note("after the worker died: ${job.await().javaClass.simpleName}")
    ask(modelA, "Say hello.")
  }

  @Test
  fun gate5_anInterruptedClipWorkflowResumesIntoAProposal() = gate(15) {
    install(modelB)
    installSpeechRecognition()
    val id = UUID.randomUUID().toString()
    val clip = InstrumentationRegistry.getInstrumentation().context.assets.open("speech_clip.mp4").let {
      container.artifacts.put("video/mp4", PrivacyScope.DEVICE_ONLY, "test:$id", it)
    }
    val beat = container.project.project.value.beats.first()
    val writing = CompletableDeferred<Unit>()
    val interrupted = launch { container.workflows.proposeFromClip(id, clip, beat.id) { writing.complete(Unit) } }
    interrupted.invokeOnCompletion { it?.let(writing::completeExceptionally) }
    writing.await()
    interrupted.cancelAndJoin()
    assertTrue(id in container.workflows.unfinishedIds())

    container.workflows.resumeAll().forEach { it.getOrThrow() }
    val proposal = container.project.proposals.value.last { it.beatId == beat.id }
    assertEquals(beat.script, container.project.project.value.beats.first().script)
    val result = container.project.acceptProposal(proposal.id)
    assertTrue("$result", result is DispatchResult.Applied)
    container.artifacts.release("test:$id")
  }

  @Test
  fun gate6a_notebookAnswersWithACitation() = gate(10) {
    install(modelB)
    container.notebookStore.add(
      "Bakery handbook",
      "The bakery opens at seven in the morning. The oven must reach 230 degrees before the bread goes in. " +
        "Sourdough rests for twelve hours in the cold room.",
    )
    val answer = container.notebook.ask("What temperature must the oven reach before the bread goes in?")
    assertTrue("$answer", answer is NotebookAnswer.Grounded)
    assertTrue((answer as NotebookAnswer.Grounded).citations.any { "230" in it.quote })
  }

  @Test
  fun gate6b_companionsKeepSeparateHistories() = gate(10) {
    install(modelB)
    val persona = "You are a warm and concise companion."
    val first = container.companionStore.create("First", persona)
    val second = container.companionStore.create("Second", persona)
    container.companion.send(first, "My dog is called Biscuit. Please remember that.")
    container.companion.send(second, "My cat is called Pepper. Please remember that.")
    val reply = container.companion.send(first, "What is my dog called?")
    assertTrue(reply.text, "biscuit" in reply.text.lowercase())
    assertTrue(container.companionStore.turns(second.id).none { "Biscuit" in it.text })
    container.companionStore.delete(first.id)
    container.companionStore.delete(second.id)
  }

  @Test
  fun gate6c_interruptingATurnLeavesNothingBehind() = gate(5) {
    install(modelB)
    val owner = Job()
    val options = SessionOptions("gate-test", owner = owner)
    val session = (host.openSession(VoiceConversation, ConversationConfig(), options) as SessionAdmission.Opened).session
    val packets = Channel<Packet<ConversationOutput>>(Channel.UNLIMITED)
    val reader = launch { session.output.collect { packets.send(it) } }
    session.send(ConversationInput.Text("Tell me a very long story about the sea."), 0)
    while (packets.receive().value !is ConversationOutput.Token) Unit
    val epoch = session.interrupt()
    while (packets.tryReceive().isSuccess) Unit
    session.send(ConversationInput.Text("Say hello."), 1)
    var tokens = 0
    while (true) {
      val packet = packets.receive()
      assertEquals(epoch, packet.epoch)
      when (packet.value) {
        is ConversationOutput.Token -> tokens++
        is ConversationOutput.TurnDone, is ConversationOutput.TurnFailed -> break
        else -> Unit
      }
    }
    assertTrue(tokens > 0)
    owner.cancel()
    val receipt = session.awaitEnd()
    reader.cancel()
    note("stopped in ${receipt.telemetry.lastStopLatencyMs} ms, ended by ${receipt.endReason}")
  }

  @Test
  fun gate6e_speechIsSpokenAndHeardOnThePhone() = gate(10) {
    val scope = PrivacyScope.DEVICE_ONLY
    val voices = host.explain(Synthesize.id, scope, listOf(ExecutionLocation.ON_DEVICE))
    assumeTrue("No voice is installed: ${voices.rejected}", voices.providers.isNotEmpty())
    installSpeechRecognition()
    val options = RequestOptions("gate-test", UUID.randomUUID().toString())
    val spoken = host.submit(Synthesize, SynthesizeInput("The yellow submarine is under the bridge."), options).orThrow().await().orThrow()
    val heard = host.submit(Transcribe, TranscribeInput(spoken.value.audio), options.copy(idempotencyKey = UUID.randomUUID().toString()))
      .orThrow().await().orThrow()
    note("${spoken.receipt.pluginId} spoke ${spoken.value.durationMs} ms and ${heard.receipt.pluginId} heard: ${heard.value.text}")
    assertTrue(heard.value.text, "submarine" in heard.value.text.lowercase() && "bridge" in heard.value.text.lowercase())
  }

  @Test
  fun gate6d_lowMemoryUnloadsIdleModels() = gate(5) {
    install(modelB)
    ask(modelB, "Say hello.")
    assertTrue(host.residentModels().isNotEmpty())
    val before = container.device.memoryBytes()
    withContext(Dispatchers.Main) { app.onTrimMemory(ComponentCallbacks2.TRIM_MEMORY_BACKGROUND) }
    withTimeout(20.seconds) { while (host.residentModels().isNotEmpty()) delay(100) }
    note("memory $before before and ${container.device.memoryBytes()} after unloading")
    ask(modelB, "Say hello.")
  }

  /** Needs `-e macPairingCode CODE`, with the code that the Mac shows. */
  @Test
  fun gate7_macRunsOnlyWhatMayLeaveThePhone() = gate(5) {
    val code = InstrumentationRegistry.getArguments().getString("macPairingCode")
    assumeTrue("No Mac was given", code != null)
    container.pairedMac.pair(requireNotNull(PairingCode.parse(code!!)))
    val input = GenerateTextInput(listOf(ChatMessage(ChatRole.USER, "Say hello.")), maxOutputTokens = 20)
    val macOnly = RequestOptions("gate-test", UUID.randomUUID().toString(), allowedLocations = listOf(ExecutionLocation.PAIRED_MAC))
    assertTrue(runCatching { host.submit(GenerateText, input, macOnly).orThrow() }.isFailure)
    val allowed = macOnly.copy(idempotencyKey = UUID.randomUUID().toString(), inlineScope = PrivacyScope.PAIRED_PEER_ALLOWED)
    val receipt = host.submit(GenerateText, input, allowed).orThrow().await().orThrow().receipt
    note("$receipt")
    assertEquals(ExecutionLocation.PAIRED_MAC, receipt.location)
    assertNotNull(receipt.peerId)
  }

  private suspend fun installSpeechRecognition() {
    container.xybridAdapter.downloadModel(SPEECH_RECOGNITION)
    val route = host.explain(Transcribe.id, PrivacyScope.DEVICE_ONLY, listOf(ExecutionLocation.ON_DEVICE))
    val metadata = Xybrid.cachedModelPath(SPEECH_RECOGNITION)?.let(::File)?.let { if (it.isDirectory) it else it.parentFile }
      ?.resolve("model_metadata.json")
    assertTrue("$route ${metadata?.takeIf { it.isFile }?.readText()}", route.providers.isNotEmpty())
  }

  private suspend fun install(model: BundleManifest) {
    val problem = container.device.info.problemWith(model.constraints)
    assertEquals("${model.id} cannot run here", null, problem)
    container.installer.ensureInstalled(model.digest)
  }

  private suspend fun submit(model: BundleManifest?, prompt: String, maxTokens: Int): JobHandle<String, GenerateTextOutput> =
    host.submit(
      GenerateText,
      GenerateTextInput(listOf(ChatMessage(ChatRole.USER, prompt)), maxOutputTokens = maxTokens, sampling = Sampling.GREEDY),
      RequestOptions("gate-test", UUID.randomUUID().toString(), modelPin = model?.let { ModelPin(it.digest) }),
    ).orThrow()

  private suspend fun ask(model: BundleManifest?, prompt: String): Pair<String, Receipt> {
    val done = submit(model, prompt, maxTokens = 60).await().orThrow()
    val r = done.receipt
    note(
      "${r.pluginId} ${r.bundleDigest.short} on ${r.actualBackend}: warm=${r.warmStart} load=${r.coldLoadMs} ms " +
        "first=${r.firstDeltaMs} ms total=${r.totalMs} ms, resident=${host.residentModels().size}, answer: ${done.value.text.take(120)}",
    )
    return done.value.text to r
  }

  private fun gate(minutes: Int, block: suspend kotlinx.coroutines.CoroutineScope.() -> Unit) = runBlocking {
    withTimeout(minutes.minutes) { block() }
  }

  private fun shell(command: String) =
    InstrumentationRegistry.getInstrumentation().uiAutomation.executeShellCommand(command).close()

  private fun note(text: String) {
    Log.i("SymbioticGate", text)
  }
}

/** The build of Whisper that runs on Xybrid's Android library. The plain `whisper-tiny` does not. */
internal const val SPEECH_RECOGNITION = "whisper-tiny-ggml"
