package ai.symbiotic.core.workflow

import ai.symbiotic.core.contracts.mesh.ArtifactRef
import ai.symbiotic.core.contracts.mesh.ArtifactStore
import ai.symbiotic.core.contracts.mesh.Digest
import ai.symbiotic.core.contracts.mesh.FailureCode
import ai.symbiotic.core.contracts.mesh.GenerateText
import ai.symbiotic.core.contracts.mesh.GenerateTextInput
import ai.symbiotic.core.contracts.mesh.GenerateTextOutput
import ai.symbiotic.core.contracts.mesh.JobFailedException
import ai.symbiotic.core.contracts.mesh.JsonSchemas
import ai.symbiotic.core.contracts.mesh.LumaFrame
import ai.symbiotic.core.contracts.mesh.Operation
import ai.symbiotic.core.contracts.mesh.PrivacyScope
import ai.symbiotic.core.contracts.mesh.TimedFrame
import ai.symbiotic.core.contracts.mesh.Transcribe
import ai.symbiotic.core.contracts.mesh.TranscribeOutput
import ai.symbiotic.core.contracts.mesh.putBytes
import ai.symbiotic.core.contracts.storage.SqlDatabase
import ai.symbiotic.core.contracts.storage.SqlRow
import ai.symbiotic.core.domain.Beat
import ai.symbiotic.core.domain.BeatKind
import ai.symbiotic.core.domain.CompositionCompiler
import ai.symbiotic.core.domain.DispatchResult
import ai.symbiotic.core.domain.MediaKind
import ai.symbiotic.core.domain.MediaRef
import ai.symbiotic.core.domain.Project
import ai.symbiotic.core.domain.ProjectCommand
import ai.symbiotic.core.domain.ProjectStore
import ai.symbiotic.core.domain.ProposalStatus
import ai.symbiotic.core.domain.VideoSegmentSpec
import ai.symbiotic.core.host.DeviceProfiles
import ai.symbiotic.core.host.FileArtifactStore
import ai.symbiotic.core.host.HostConfig
import ai.symbiotic.core.host.InferenceHost
import ai.symbiotic.core.host.SqlJobJournal
import ai.symbiotic.core.providers.SceneDetectorPlugin
import ai.symbiotic.core.spi.ArtifactAccess
import ai.symbiotic.core.spi.BundleOrigin
import ai.symbiotic.core.spi.CancelSignal
import ai.symbiotic.core.spi.InventorySource
import ai.symbiotic.core.spi.LoadConfig
import ai.symbiotic.core.spi.LoadedModel
import ai.symbiotic.core.spi.PluginResult
import ai.symbiotic.core.spi.ProbeLevel
import ai.symbiotic.core.spi.ProbeVerdict
import ai.symbiotic.core.spi.RuntimePlugin
import ai.symbiotic.core.spi.VerifiedBundle
import ai.symbiotic.core.spi.write
import java.sql.DriverManager
import java.util.concurrent.atomic.AtomicInteger
import kotlin.io.path.createTempDirectory
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class BeatWorkflowsTest {
  private val dir = createTempDirectory("workflow").toFile()
  private val store = FileArtifactStore(dir.resolve("artifacts"))
  private val hosts = mutableListOf<InferenceHost>()
  private val beat = Beat(
    "b1", BeatKind.HOOK, "old script", anchor = MediaRef("file:///a.mp4", MediaKind.VIDEO, 4_000_000),
  )
  private val project = ProjectStore(Project("p", beats = listOf(beat)))

  @After
  fun tearDown() = runBlocking {
    hosts.forEach { it.stop() }
    dir.deleteRecursively()
    Unit
  }

  private class Engine(val answer: suspend (String) -> String) : RuntimePlugin, InventorySource {
    val transcriptions = AtomicInteger()
    val generations = AtomicInteger()
    override val pluginId = "engine"
    override val sourceId = "engine"
    override val supportedOperations = setOf(Transcribe.id, GenerateText.id)
    private val bundle = VerifiedBundle(
      Digest.of("engine"), "engine", BundleOrigin.BUILT_IN, setOf(pluginId), supportedOperations, 0, 0,
    )

    override suspend fun bundles() = listOf(bundle)

    override suspend fun probe(bundle: VerifiedBundle, level: ProbeLevel) = ProbeVerdict.Pass

    override suspend fun load(bundle: VerifiedBundle, config: LoadConfig) = object : LoadedModel {
      override val bundleDigest = bundle.digest
      override val actualBackend = "cpu"
      override val estimatedFootprintBytes = 0L

      override suspend fun unload() = Unit

      @Suppress("UNCHECKED_CAST")
      override suspend fun <I : Any, D : Any, O : Any> execute(
        operation: Operation<I, D, O>, input: I, artifacts: ArtifactAccess, emitDelta: suspend (D) -> Unit, cancelSignal: CancelSignal,
      ): PluginResult<O> {
        if (operation == Transcribe) {
          transcriptions.incrementAndGet()
          return PluginResult.Completed(TranscribeOutput("make it punchy", transcript = artifacts.write("text/plain", byteArrayOf(1)))) as PluginResult<O>
        }
        generations.incrementAndGet()
        val text = answer((input as GenerateTextInput).messages.last().text)
        return PluginResult.Completed(GenerateTextOutput(text, JsonSchemas.parseModelOutput(text))) as PluginResult<O>
      }
    }
  }

  private class Database(path: String) : SqlDatabase {
    private val connection = DriverManager.getConnection("jdbc:sqlite:$path")

    override fun execute(sql: String, vararg args: Any?) {
      connection.prepareStatement(sql).use { st ->
        args.forEachIndexed { i, v -> st.setObject(i + 1, v) }
        st.execute()
      }
    }

    override fun <T> query(sql: String, vararg args: Any?, map: (SqlRow) -> T): List<T> =
      connection.prepareStatement(sql).use { st ->
        args.forEachIndexed { i, v -> st.setObject(i + 1, v) }
        val rs = st.executeQuery()
        val row = object : SqlRow {
          override fun string(column: Int): String? = rs.getString(column + 1)

          override fun long(column: Int) = rs.getLong(column + 1)
        }
        buildList { while (rs.next()) add(map(row)) }
      }

    override fun <T> transaction(block: () -> T): T = block()
  }

  private inner class Extractor : ClipExtractor {
    val calls = AtomicInteger()

    override suspend fun audio(clip: ArtifactRef, artifacts: ArtifactStore, owner: String): ArtifactRef {
      calls.incrementAndGet()
      return artifacts.putDerived("audio/wav", listOf(clip), owner, "pcm".byteInputStream())
    }

    override suspend fun frames(clip: ArtifactRef, artifacts: ArtifactStore, owner: String): ClipFrames {
      calls.incrementAndGet()
      val frames = listOf(10, 10, 240, 240).mapIndexed { i, v ->
        val bytes = LumaFrame(4, 4, ByteArray(16) { v.toByte() }).encode()
        TimedFrame(i * 1_000L, artifacts.putDerived(LumaFrame.MIME_TYPE, listOf(clip), owner, bytes.inputStream()))
      }
      return ClipFrames(frames, 4_000)
    }
  }

  private fun host(engine: Engine): InferenceHost {
    val scenes = SceneDetectorPlugin()
    return InferenceHost(
      store, SqlJobJournal(Database(dir.resolve("jobs.db").path)), listOf(engine, scenes), listOf(engine, scenes),
      DeviceProfiles(null, "test"), config = HostConfig(retryDelayMs = 1),
    ).also { hosts += it }
  }

  private fun workflows(host: InferenceHost, extractor: ClipExtractor = Extractor()) =
    BeatWorkflows(host, store, WorkflowLedger(dir.resolve("workflows")), extractor) { project }

  private suspend fun artifact(type: String) = store.putBytes(byteArrayOf(1, 2, 3), type, PrivacyScope.DEVICE_ONLY, "test")

  private val good = """{"summary": "Shorter", "script": "New script", "headline": "Wow"}"""

  @Test
  fun aVoiceNoteBecomesAProposalThatWaitsForReview() = runBlocking {
    val seen = mutableListOf<String>()
    val flows = workflows(host(Engine { seen += it; good }))
    val proposal = flows.rewriteFromVoice("w1", artifact("audio/wav"), "b1")
    assertTrue(seen.single().contains("old script") && seen.single().contains("make it punchy"))
    assertEquals(ProposalStatus.PENDING, proposal.status)
    assertEquals("old script", project.project.value.beats[0].script)
    assertTrue(project.acceptProposal(proposal.id) is DispatchResult.Applied)
    val spec = CompositionCompiler.compile(project.project.value)
    assertEquals("Wow", (spec.primaryVideo.single() as VideoSegmentSpec.Clip).overlays.single().text)
    assertTrue(flows.unfinishedIds().isEmpty())
  }

  @Test
  fun aClipWorkflowKilledAfterSpeechResumesWithoutRepeatingIt() = runBlocking {
    withTimeout(20_000) {
      val generating = CompletableDeferred<Unit>()
      val first = Engine {
        generating.complete(Unit)
        CompletableDeferred<String>().await()
      }
      val extractor = Extractor()
      val doomed = launch { workflows(host(first), extractor).proposeFromClip("w1", artifact("video/mp4"), "b1") }
      generating.await()

      // A second host on the same files stands in for the restarted process.
      project.dispatch(listOf(ProjectCommand.SetScript("b1", "typed while waiting")), baseRevision = 0)
      val second = Engine { good }
      val revived = host(second)
      revived.start()
      val proposal = workflows(revived, extractor).resumeAll().single().getOrThrow()
      assertEquals(1, first.transcriptions.get())
      assertEquals(0, second.transcriptions.get())
      assertEquals(1, second.generations.get())
      assertEquals("Demuxing ran once", 2, extractor.calls.get())
      assertEquals("The edit made meanwhile wins", ProposalStatus.CONFLICTED, proposal.status)
      assertTrue(project.acceptProposal(proposal.id) is DispatchResult.Conflict)
      assertEquals("typed while waiting", project.project.value.beats[0].script)
      doomed.cancel()
    }
  }

  @Test
  fun aFailedStageKeepsTheWorkflowForARetryAndProposesNothing() = runBlocking {
    var answer = "I cannot do that"
    val engine = Engine { answer }
    val flows = workflows(host(engine))
    val note = artifact("audio/wav")
    val error = runCatching { flows.rewriteFromVoice("w1", note, "b1") }.exceptionOrNull() as JobFailedException
    assertTrue(error.message!!.contains(FailureCode.INVALID_OUTPUT.name))
    assertTrue(project.proposals.value.isEmpty())
    assertEquals(listOf("w1"), flows.unfinishedIds())
    answer = good
    flows.resumeAll().single().getOrThrow()
    assertEquals("Speech was not repeated", 1, engine.transcriptions.get())
  }
}
