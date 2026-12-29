package ai.symbiotic.app

import ai.symbiotic.app.data.EvidenceEntry
import ai.symbiotic.core.contracts.mesh.Admission
import ai.symbiotic.core.contracts.mesh.ArtifactRef
import ai.symbiotic.core.contracts.mesh.CancelDisposition
import ai.symbiotic.core.contracts.mesh.ChatMessage
import ai.symbiotic.core.contracts.mesh.ChatRole
import ai.symbiotic.core.contracts.mesh.ConversationConfig
import ai.symbiotic.core.contracts.mesh.ConversationInput
import ai.symbiotic.core.contracts.mesh.ConversationOutput
import ai.symbiotic.core.contracts.mesh.DetectScenes
import ai.symbiotic.core.contracts.mesh.DetectScenesInput
import ai.symbiotic.core.contracts.mesh.Digest
import ai.symbiotic.core.contracts.mesh.ExecutionLocation
import ai.symbiotic.core.contracts.mesh.FailureCode
import ai.symbiotic.core.contracts.mesh.GenerateText
import ai.symbiotic.core.contracts.mesh.GenerateTextInput
import ai.symbiotic.core.contracts.mesh.GenerateTextOutput
import ai.symbiotic.core.contracts.mesh.JobHandle
import ai.symbiotic.core.contracts.mesh.JobState
import ai.symbiotic.core.contracts.mesh.LumaFrame
import ai.symbiotic.core.contracts.mesh.ModelPin
import ai.symbiotic.core.contracts.mesh.MonoResampler
import ai.symbiotic.core.contracts.mesh.Outcome
import ai.symbiotic.core.contracts.mesh.Packet
import ai.symbiotic.core.contracts.mesh.PrivacyScope
import ai.symbiotic.core.contracts.mesh.Receipt
import ai.symbiotic.core.contracts.mesh.RequestOptions
import ai.symbiotic.core.contracts.mesh.Sampling
import ai.symbiotic.core.contracts.mesh.SceneInterval
import ai.symbiotic.core.contracts.mesh.SessionAdmission
import ai.symbiotic.core.contracts.mesh.SessionOptions
import ai.symbiotic.core.contracts.mesh.Synthesize
import ai.symbiotic.core.contracts.mesh.SynthesizeInput
import ai.symbiotic.core.contracts.mesh.TimedFrame
import ai.symbiotic.core.contracts.mesh.Transcribe
import ai.symbiotic.core.contracts.mesh.TranscribeInput
import ai.symbiotic.core.contracts.mesh.VoiceConversation
import ai.symbiotic.core.contracts.mesh.WavAudio
import ai.symbiotic.core.contracts.mesh.orThrow
import ai.symbiotic.core.contracts.mesh.readBytes
import ai.symbiotic.core.domain.DispatchResult
import ai.symbiotic.core.domain.ProjectCommand
import ai.symbiotic.core.host.Evidence
import ai.symbiotic.core.host.install.InstallException
import ai.symbiotic.core.host.install.InstallPhase
import ai.symbiotic.core.host.install.InstallStatus
import ai.symbiotic.core.host.install.StarterCatalog
import ai.symbiotic.core.peer.PairingCode
import ai.symbiotic.core.spi.BundleManifest
import ai.symbiotic.feature.notebook.NotebookAnswer
import ai.xybrid.Xybrid
import android.app.ActivityManager
import android.content.ComponentCallbacks2
import android.os.Build
import android.os.Process
import android.os.SystemClock
import android.system.Os
import android.util.Log
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import java.io.File
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.UUID
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.Json
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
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
  @get:org.junit.Rule val proofPower = MeshProofPower()
  private val app: SymbioticApplication = ApplicationProvider.getApplicationContext()
  private val container get() = app.container
  private val host get() = container.host
  private val modelA = StarterCatalog.qwen3LiteRt
  private val modelB = StarterCatalog.qwen25Gguf

  /** With `-e stoppedAt BYTES`, the script already stopped the application during this download. */
  @Test
  fun gate2a_firstLaunchInstallsAModel() = gate(20) {
    InstrumentationRegistry.getArguments().getString("stoppedAt")?.toLong()?.let { before ->
      val large = { it: InstallStatus -> it.totalBytes > 100_000_000 }
      val resumed = container.installer.status.first { all -> all.values.any { large(it) && it.phase == InstallPhase.DOWNLOADING && it.doneBytes > 0 } }
        .values.filter(large).maxOf { it.doneBytes }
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

  /** Fills the disk, so it runs only on an emulator. */
  @Test
  fun gate2d_lowStorageStopsAnInstallUntilThereIsRoom() = gate(15) {
    assumeTrue("Only on an emulator", Build.HARDWARE in setOf("ranchu", "goldfish"))
    install(modelB)
    host.removeBundle(modelB.digest)
    val filler = app.filesDir.resolve("filler")
    try {
      RandomAccessFile(filler, "rw").use { Os.posix_fallocate(it.fd, 0, app.filesDir.usableSpace - modelB.downloadBytes / 2) }
      val problem = runCatching { container.installer.ensureInstalled(modelB.digest) }.exceptionOrNull()
      note("low storage: ${problem?.message}")
      assertTrue("$problem", problem is InstallException)
      assertTrue(container.installer.bundles().none { it.digest == modelB.digest })
    } finally {
      filler.delete()
    }
    install(modelB)
    assertTrue(container.installer.bundles().any { it.digest == modelB.digest })
  }

  @Test
  fun gate3_enginesSwitchThereAndBackOffline() = gate(10) {
    install(modelA)
    install(modelB)
    shell("cmd connectivity airplane-mode enable")
    try {
      withTimeout(30.seconds) { while (container.device.downloadProblem() != "Waiting for a network") delay(200) }
      // The answers are in the questions, because this checks the engines and not what a small model knows.
      val questions = listOf(
        Triple(modelA, "My umbrella is purple. What colour is my umbrella?", "purple"),
        Triple(modelB, "The meeting is on Thursday. On which day is the meeting?", "thursday"),
        Triple(modelA, "My cat is called Biscuit. What is my cat called?", "biscuit"),
      )
      for ((model, question, answer) in questions) {
        val (text, receipt) = ask(model, question)
        assertTrue(text, answer in text.lowercase())
        assertEquals(ExecutionLocation.ON_DEVICE, receipt.location)
        assertTrue(receipt.pluginId in model.pluginIds)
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
    val outcome = host.submit(GenerateText, input, options).orThrow().await()
    assertEquals(FailureCode.PIN_UNAVAILABLE, (outcome as Outcome.Failed).code)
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
    val job = host.submit(GenerateText, GenerateTextInput(
      listOf(ChatMessage(ChatRole.USER, "Write a very long story about a lighthouse keeper.")),
      maxOutputTokens = 64, sampling = Sampling.GREEDY,
    ), RequestOptions("gate-test", UUID.randomUUID().toString(),
      modelPin = ModelPin(modelA.digest, StarterCatalog.LITERT_LM_PLUGIN))).orThrow()
    job.deltas().first()
    val worker = app.getSystemService(ActivityManager::class.java).runningAppProcesses.first { it.processName.endsWith(":inference") }
    Process.killProcess(worker.pid)
    val recovered = job.await().orThrow()
    assertTrue(recovered.receipt.attempt >= 2)
    assertTrue(recovered.value.text.isNotBlank())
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
  fun gate5b_aSpokenChangeBecomesOneUndoableEdit() = gate(10) {
    install(modelB)
    installSpeechRecognition()
    val project = container.project
    val beat = project.project.value.beats[1]
    val script = "Our bakery opens at seven in the morning, and the bread is warm."
    write(beat.id, script)
    // A small model sometimes returns the script as it was, and the workflow then says so.
    val (note, proposal) = listOf(
      "Change the opening time to nine.",
      "Write a new script about a flower shop.",
      "Say only that the bakery is closed today.",
    ).firstNotNullOf { instruction ->
      val spoken = speak(instruction)
      runCatching { container.workflows.rewriteFromVoice(UUID.randomUUID().toString(), spoken, beat.id) }
        .onFailure { if ("no change" !in it.message.orEmpty()) throw it else note("no change for: $instruction") }
        .getOrNull()?.let { spoken to it }
    }
    assertEquals("Nothing changes before the review", script, scriptOf(beat.id))
    note("rewrite: ${proposal.commands}")
    assertTrue(project.acceptProposal(proposal.id) is DispatchResult.Applied)
    val rewritten = scriptOf(beat.id)
    assertNotEquals(script, rewritten)
    project.undo()
    assertEquals(script, scriptOf(beat.id))
    project.redo()
    assertEquals(rewritten, scriptOf(beat.id))
    assertTrue(project.acceptProposal(proposal.id) is DispatchResult.AlreadyApplied)

    write(beat.id, script)
    val late = container.workflows.rewriteFromVoice(UUID.randomUUID().toString(), note, beat.id)
    write(beat.id, "I wrote this while the model was working.")
    assertTrue(project.acceptProposal(late.id) is DispatchResult.Conflict)
    assertEquals("I wrote this while the model was working.", scriptOf(beat.id))
    project.rejectProposal(late.id)
  }

  /** Two equally bright patterns, which a comparison of brightness cannot tell apart reliably. */
  @Test
  fun gate5c_theVisionModelFindsACut() = gate(5) {
    install(StarterCatalog.sceneModel)
    host.activate(DetectScenes.id, StarterCatalog.sceneModel.digest).getOrThrow()
    val owner = "test:${UUID.randomUUID()}"
    suspend fun frame(atMs: Long, pixel: (Int, Int) -> Boolean): TimedFrame {
      val luma = ByteArray(96 * 96) { if (pixel(it % 96, it / 96)) -1 else 0 }
      return TimedFrame(atMs, container.artifacts.put(LumaFrame.MIME_TYPE, PrivacyScope.DEVICE_ONLY, owner, LumaFrame(96, 96, luma).encode().inputStream()))
    }
    val frames = List(4) { i -> frame(i * 500L) { x, _ -> (x + i) / 12 % 2 == 0 } } +
      List(4) { i -> frame(2_000 + i * 500L) { x, y -> (x - 48) * (x - 48) + (y - 48 - i) * (y - 48 - i) < 1_466 } }
    val done = host.submit(DetectScenes, DetectScenesInput(frames, 4_000), RequestOptions("gate-test", owner)).orThrow().await().orThrow()
    note("scenes from ${done.receipt.pluginId}: ${done.value.scenes}")
    assertEquals(StarterCatalog.sceneModel.digest, done.receipt.bundleDigest)
    assertEquals(listOf(SceneInterval(0, 2_000), SceneInterval(2_000, 4_000)), done.value.scenes)
    container.artifacts.release(owner)
  }

  @Test
  fun gate6a_notebookAnswersWithACitation() = gate(10) {
    install(modelB)
    container.notebookStore.add(
      "Bakery handbook",
      "The bakery opens at seven in the morning. The oven must reach 230 degrees before the bread goes in. " +
        "Sourdough rests for twelve hours in the cold room.",
    )
    // Search by meaning works once the passages are embedded, and by words before that.
    container.notebook.embedNewPassages()
    assertNotNull(container.notebookStore.vectorModel())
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
    installSpeechRecognition()
    val options = RequestOptions("gate-test", UUID.randomUUID().toString())
    val heard = host.submit(Transcribe, TranscribeInput(speak("The yellow submarine is under the bridge.")), options)
      .orThrow().await().orThrow()
    note("${heard.receipt.pluginId} heard: ${heard.value.text}")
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

  /** Android reports heat through the same service that this command overrides. */
  @Test
  fun gate6f_heatUnloadsIdleModels() = gate(5) {
    install(modelB)
    ask(modelB, "Say hello.")
    assertTrue(host.residentModels().isNotEmpty())
    try {
      shell("cmd thermalservice override-status 3")
      withTimeout(20.seconds) { while (host.residentModels().isNotEmpty()) delay(100) }
      ask(modelB, "Say hello.")
    } finally {
      shell("cmd thermalservice reset")
    }
  }

  @Test
  fun gate6g_aSpokenTurnIsHeardAnsweredAndSpoken() = gate(10) {
    install(modelB)
    installSpeechRecognition()
    val question = requireNotNull(WavAudio.decode(container.artifacts.readBytes(speak("What colour is the sky on a clear day?"))))
    val owner = Job()
    val session = (host.openSession(VoiceConversation, ConversationConfig(), SessionOptions("gate-test", owner = owner)) as SessionAdmission.Opened).session
    val heard = StringBuilder()
    var speechBytes = 0
    val turn = async {
      session.output.first { packet ->
        val output = packet.value
        when (output) {
          is ConversationOutput.Heard -> heard.append(output.text)
          is ConversationOutput.Speech -> speechBytes += output.pcm16.size
          else -> Unit
        }
        output is ConversationOutput.TurnDone || output is ConversationOutput.TurnFailed
      }.value
    }
    val samples = ShortArray(question.pcm16.size / 2)
    ByteBuffer.wrap(question.pcm16).order(ByteOrder.LITTLE_ENDIAN).asShortBuffer().get(samples)
    val pcm = MonoResampler(question.sampleRateHz, channels = 1, targetRateHz = 16_000).append(samples)
    for (start in pcm.indices step 3_200) {
      session.send(ConversationInput.Audio(pcm.copyOfRange(start, minOf(start + 3_200, pcm.size))), start / 32L)
    }
    session.send(ConversationInput.EndOfSpeech, pcm.size / 32L)
    val end = turn.await()
    note("heard \"$heard\", answered $end with $speechBytes bytes of speech")
    assertTrue("$end", end is ConversationOutput.TurnDone)
    assertTrue("$heard", "sky" in heard.toString().lowercase())
    assertTrue(speechBytes > 0)
    owner.cancel()
    session.awaitEnd()
  }

  /** Every job and session above left a record, and no record holds what was said. */
  @Test
  fun gate6h_evidenceCoversEveryEndingWithoutContent() = gate(5) {
    install(modelB)
    val secret = "xylophone-${UUID.randomUUID()}"
    ask(modelB, "Repeat this word: $secret")
    val cancelled = submit(modelB, "Write a very long story about $secret.", maxTokens = 1_000)
    cancelled.deltas().first()
    cancelled.cancel()
    cancelled.await()
    val log = container.evidence.file.readText()
    val entries = log.lines().filter { it.isNotBlank() }.map { Json.decodeFromString(EvidenceEntry.serializer(), it).evidence }
    val jobs = entries.filterIsInstance<Evidence.JobEnded>()
    assertTrue(jobs.any { it.state == JobState.COMPLETED && it.receipt != null })
    assertNotNull(jobs.last { it.state == JobState.CANCELLED }.cancelLatencyMs)
    assertFalse(secret in log)
  }

  /** Needs `-e macPairingCode CODE`, with the code that the Mac shows. */
  @Test
  fun gate7_macRunsOnlyWhatMayLeaveThePhone() = gate(8) {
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

    // Without a network the Mac cannot answer. The job must end visibly, and the Mac must work again afterwards.
    val long = input.copy(messages = listOf(ChatMessage(ChatRole.USER, "Write a very long story.")), maxOutputTokens = 1_000)
    val cut = host.submit(GenerateText, long, allowed.copy(idempotencyKey = UUID.randomUUID().toString())).orThrow()
    cut.deltas().first()
    shell("cmd connectivity airplane-mode enable")
    try {
      delay(10.seconds)
    } finally {
      shell("cmd connectivity airplane-mode disable")
    }
    note("after the link was cut: ${withTimeout(2.minutes) { cut.await() }.javaClass.simpleName}")
    withTimeout(60.seconds) { while (container.device.downloadProblem() == "Waiting for a network") delay(500) }
    val back = host.submit(GenerateText, input, allowed.copy(idempotencyKey = UUID.randomUUID().toString())).orThrow().await().orThrow()
    assertEquals(ExecutionLocation.PAIRED_MAC, back.receipt.location)
  }

  private fun scriptOf(beatId: String) = container.project.project.value.beats.first { it.id == beatId }.script

  private suspend fun write(beatId: String, script: String) {
    val project = container.project
    val result = project.dispatch(listOf(ProjectCommand.SetScript(beatId, script)), project.project.value.revision)
    assertTrue("$result", result is DispatchResult.Applied)
  }

  /** Uses the phone's own voice as the speaker, or skips the test when it has none. */
  private suspend fun speak(text: String): ArtifactRef {
    val voices = host.explain(Synthesize.id, PrivacyScope.DEVICE_ONLY, listOf(ExecutionLocation.ON_DEVICE))
    assumeTrue("No voice is installed: ${voices.rejected}", voices.providers.isNotEmpty())
    val options = RequestOptions("gate-test", UUID.randomUUID().toString())
    return host.submit(Synthesize, SynthesizeInput(text), options).orThrow().await().orThrow().value.audio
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
