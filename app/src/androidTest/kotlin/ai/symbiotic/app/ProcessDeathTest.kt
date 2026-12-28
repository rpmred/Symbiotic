package ai.symbiotic.app

import ai.symbiotic.app.data.EvidenceEntry
import ai.symbiotic.core.contracts.mesh.GenerateText
import ai.symbiotic.core.contracts.mesh.PrivacyScope
import ai.symbiotic.core.contracts.mesh.Transcribe
import ai.symbiotic.core.host.Evidence
import ai.symbiotic.core.host.install.StarterCatalog
import android.os.Process
import android.os.SystemClock
import android.util.Log
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import kotlin.time.Duration.Companion.minutes
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.Json
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith

/**
 * Kills the application after speech recognition finished and checks what the next process does. The
 * script runs the two halves separately, because the first one ends its own process.
 */
@RunWith(AndroidJUnit4::class)
class ProcessDeathTest {
  private val container = ApplicationProvider.getApplicationContext<SymbioticApplication>().container
  private val half = InstrumentationRegistry.getArguments().getString("processDeath")

  @Test
  fun gate5_part1_dieWhileTheProposalIsWritten(): Unit = runBlocking {
    assumeTrue("Run by the script", half == "die")
    withTimeout(15.minutes) {
      container.installer.ensureInstalled(StarterCatalog.qwen25Gguf.digest)
      container.xybridAdapter.downloadModel(SPEECH_RECOGNITION)
      val clip = InstrumentationRegistry.getInstrumentation().context.assets.open("speech_clip.mp4").let {
        container.artifacts.put("video/mp4", PrivacyScope.DEVICE_ONLY, "test:$WORKFLOW", it)
      }
      val beat = container.project.project.value.beats.last()
      container.workflows.proposeFromClip(WORKFLOW, clip, beat.id) {
        Log.i("SymbioticGate", "killing the process")
        Process.killProcess(Process.myPid())
      }
    }
    error("The process outlived the workflow")
  }

  @Test
  fun gate5_part2_theNextProcessFinishesWithoutListeningAgain(): Unit = runBlocking {
    assumeTrue("Run by the script", half == "resume")
    val beat = container.project.project.value.beats.last()
    assertTrue("Nothing was transcribed before the kill", finished(Transcribe.id).isNotEmpty())
    // The application resumes unfinished workflows by itself when it starts.
    val proposal = withTimeout(10.minutes) { container.project.proposals.first { all -> all.any { it.beatId == beat.id } } }
      .last { it.beatId == beat.id }
    val startedAt = System.currentTimeMillis() - (SystemClock.elapsedRealtime() - Process.getStartElapsedRealtime())
    val (before, after) = finished(Transcribe.id).partition { it < startedAt }
    assertTrue("Nothing was transcribed before the kill", before.isNotEmpty())
    assertEquals("Speech recognition ran again", emptyList<Long>(), after)
    assertTrue("The proposal was not written by this process", finished(GenerateText.id).any { it >= startedAt })
    Log.i("SymbioticGate", "resumed after a kill: ${proposal.provenance}")
    container.project.rejectProposal(proposal.id)
  }

  /** When each completed job of this kind ended, over every process so far. */
  private fun finished(operationId: String): List<Long> = container.evidence.file.takeIf { it.exists() }?.readLines().orEmpty()
    .mapNotNull { (Json.decodeFromString(EvidenceEntry.serializer(), it).evidence as? Evidence.JobEnded)?.receipt }
    .filter { it.operationId == operationId }
    .map { it.completedAtMs }

  private companion object {
    const val WORKFLOW = "process-death"
  }
}
