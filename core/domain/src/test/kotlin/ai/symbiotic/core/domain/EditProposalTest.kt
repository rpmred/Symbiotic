package ai.symbiotic.core.domain

import kotlin.io.path.createTempDirectory
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class EditProposalTest {
  private val initial = Project(
    id = "p",
    beats = listOf(Beat("b1", BeatKind.HOOK, "one"), Beat("b2", BeatKind.TAKEAWAY_CTA, "two")),
  )

  private fun proposal(store: ProjectStore, job: String = "job-1", beatId: String = "b1", text: String = "better") = EditProposal(
    id = "proposal-$job",
    projectId = "p",
    beatId = beatId,
    baseRevision = store.project.value.revision,
    baseBeatDigest = store.project.value.beats.first { it.id == beatId }.digest(),
    summary = "Rewrite",
    commands = listOf(ProjectCommand.SetScript(beatId, text)),
    provenance = ProposalProvenance(job, "plugin", "digest", "cpu"),
  )

  private fun ProjectStore.script(index: Int) = project.value.beats[index].script

  @Test
  fun acceptingIsOneUndoStepAndHappensOnce() = runTest {
    val store = ProjectStore(initial)
    val filed = store.submitProposal(proposal(store)).getOrThrow()
    assertEquals("one", store.script(0))
    assertTrue(store.acceptProposal(filed.id) is DispatchResult.Applied)
    assertTrue(store.acceptProposal(filed.id) is DispatchResult.AlreadyApplied)
    assertEquals(1, store.commandLog.size)
    store.undo()
    assertEquals("one", store.script(0))
    assertTrue("Undo does not make the job applicable again", store.acceptProposal(filed.id) is DispatchResult.AlreadyApplied)
  }

  @Test
  fun anEditToTheSameBeatParksTheProposalAndKeepsTheNewerText() = runTest {
    val store = ProjectStore(initial)
    val stale = proposal(store)
    store.dispatch(listOf(ProjectCommand.SetScript("b1", "typed by hand")), baseRevision = 0)
    val filed = store.submitProposal(stale).getOrThrow()
    assertEquals(ProposalStatus.CONFLICTED, filed.status)
    assertTrue(store.acceptProposal(filed.id) is DispatchResult.Conflict)
    assertEquals("typed by hand", store.script(0))
    assertTrue(store.acceptProposal(filed.id, overwriteConflict = true) is DispatchResult.Applied)
    assertEquals("better", store.script(0))
  }

  @Test
  fun anEditDuringReviewIsAlsoAConflict() = runTest {
    val store = ProjectStore(initial)
    val filed = store.submitProposal(proposal(store)).getOrThrow()
    store.dispatch(listOf(ProjectCommand.SetScript("b1", "typed by hand")), baseRevision = 0)
    assertTrue(store.acceptProposal(filed.id) is DispatchResult.Conflict)
    assertEquals(ProposalStatus.CONFLICTED, store.proposals.value.single().status)
    assertEquals("typed by hand", store.script(0))
  }

  @Test
  fun anEditToAnotherBeatIsNotAConflict() = runTest {
    val store = ProjectStore(initial)
    val base = proposal(store)
    store.dispatch(listOf(ProjectCommand.SetScript("b2", "changed")), baseRevision = 0)
    val filed = store.submitProposal(base).getOrThrow()
    assertTrue(store.acceptProposal(filed.id) is DispatchResult.Applied)
    assertEquals(listOf("better", "changed"), store.project.value.beats.map { it.script })
  }

  @Test
  fun aProposalMayOnlyTouchItsOwnBeat() = runTest {
    val store = ProjectStore(initial)
    val sneaky = proposal(store).copy(commands = listOf(ProjectCommand.SetScript("b2", "x")))
    assertTrue(store.submitProposal(sneaky).isFailure)
  }

  @Test
  fun aBaseFromBeforeAnUndoNeverMatchesByRevision() = runTest {
    val store = ProjectStore(initial)
    store.dispatch(listOf(ProjectCommand.SetScript("b1", "branch A")), baseRevision = 0)
    store.undo()
    store.dispatch(listOf(ProjectCommand.SetScript("b1", "branch B")), baseRevision = 2)
    assertEquals(3, store.project.value.revision)
    assertTrue(store.dispatch(listOf(ProjectCommand.SetScript("b1", "late")), baseRevision = 1) is DispatchResult.Rejected)
    assertEquals(store.project.value, ProjectStore.replay(initial, store.commandLog))
    assertEquals(listOf(LogKind.EDIT, LogKind.UNDO, LogKind.EDIT), store.commandLog.map { it.kind })
  }

  @Test
  fun aRestartKeepsHistoryAndTheAppliedJob() = runTest {
    val dir = createTempDirectory("project").toFile()
    val file = FileProjectPersistence(dir.resolve("project.json"))
    val before = ProjectStore(ProjectSnapshot(initial), file)
    val filed = before.submitProposal(proposal(before)).getOrThrow()
    before.acceptProposal(filed.id)
    val after = ProjectStore(file.load()!!, file)
    assertEquals(before.project.value, after.project.value)
    assertEquals(filed.id, after.submitProposal(proposal(after)).getOrThrow().id)
    assertTrue(after.acceptProposal(filed.id) is DispatchResult.AlreadyApplied)
    assertEquals("one", after.undo()!!.beats[0].script)
    dir.deleteRecursively()
  }
}
