package ai.symbiotic.core.domain

import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ProjectStoreAndCompilerTest {

  private fun fourBeatProject(): Project {
    val beats = listOf(BeatKind.HOOK, BeatKind.CONTEXT_NEWS, BeatKind.INSIGHT_PIVOT, BeatKind.TAKEAWAY_CTA)
      .mapIndexed { idx, kind ->
        Beat(
          id = "b${idx + 1}",
          kind = kind,
          script = "Beat ${idx + 1}",
          voice = MediaRef("file:///voice_${idx + 1}.wav", MediaKind.AUDIO, 2_000_000L),
          anchor = MediaRef("file:///anchor_${idx + 1}.mp4", MediaKind.VIDEO, 2_000_000L),
        )
      }
    return Project(id = "proj-1", revision = 0L, beats = beats)
  }

  @Test
  fun lateGenerationCannotOverwriteAnEditAfterUndoOrRestart() = runTest {
    val initial = fourBeatProject()
    val store = ProjectStore(initial)
    store.dispatch(listOf(ProjectCommand.SetScript("b1", "harbour")), 0)
    val delayed = store.project.value.revision
    store.undo()
    assertEquals(store.project.value, ProjectStore.replay(initial, store.commandLog))
    store.dispatch(listOf(ProjectCommand.SetScript("b1", "orchard")), 2)
    val restored = ProjectStore.restore(initial, store.commandLog)
    assertFalse(restored.canRedo)
    assertTrue(restored.dispatch(listOf(ProjectCommand.SetScript("b1", "late")), delayed) is DispatchResult.Rejected)
    assertEquals("orchard", restored.project.value.beats.first().script)
    restored.undo()
    restored.redo()
    assertEquals(5L, restored.project.value.revision)
    assertEquals(restored.project.value, ProjectStore.replay(initial, restored.commandLog))
  }

  @Test
  fun oneWriterEnforcesRevisionsUndoRedoAndReplay() = runTest {
    val initial = fourBeatProject()
    val store = ProjectStore(initial)

    val cut = Cutaway("cut-1", MediaRef("file:///broll.mp4", MediaKind.VIDEO, 3_000_000L), 500_000L, 1_000_000L, 0L)
    val r1 = store.dispatch(listOf(ProjectCommand.AddCutaway("b2", cut)), baseRevision = 0L, origin = "ui")
    assertTrue(r1 is DispatchResult.Applied)
    assertEquals(1L, store.project.value.revision)

    // Stale revision must be refused whole-batch with zero mutation.
    val stale = store.dispatch(listOf(ProjectCommand.SetScript("b1", "stale")), baseRevision = 0L)
    assertTrue(stale is DispatchResult.Rejected)
    assertEquals("Beat 1", store.project.value.beats[0].script)

    // Overlapping cutaway inside a multi-command batch must refuse the ENTIRE batch.
    val overlap = Cutaway("cut-2", MediaRef("file:///broll2.mp4", MediaKind.VIDEO, 2_000_000L), 900_000L, 500_000L, 0L)
    val badBatch = store.dispatch(
      listOf(ProjectCommand.SetScript("b1", "should-rollback"), ProjectCommand.AddCutaway("b2", overlap)),
      baseRevision = 1L,
    )
    assertTrue(badBatch is DispatchResult.Rejected)
    assertEquals("Beat 1", store.project.value.beats[0].script)
    assertEquals(1L, store.project.value.revision)

    // Replay command log rebuilds exact project state.
    val rebuilt = ProjectStore.replay(initial, store.commandLog)
    assertEquals(store.project.value, rebuilt)

    // Undo / redo
    assertTrue(store.canUndo)
    store.undo()
    assertEquals("Undo is a new revision, so an old base can never match again", 2L, store.project.value.revision)
    assertTrue(store.project.value.beats[1].cutaways.isEmpty())
    store.redo()
    assertEquals(3L, store.project.value.revision)
    assertEquals(1, store.project.value.beats[1].cutaways.size)
    assertEquals(store.project.value, ProjectStore.replay(initial, store.commandLog))
  }

  @Test
  fun scarletAiPendingBatchSupportsKeepAndAtomicUndo() = runTest {
    val store = ProjectStore(fourBeatProject())
    val batch = store.proposeAiBatch(
      id = "ai-1",
      origin = "open-notebook-llm",
      summary = "Tighten hook and add lower third",
      commands = listOf(
        ProjectCommand.SetScript("b1", "Sharper hook"),
        ProjectCommand.AddOverlay("b1", OverlaySpec("ov-1", OverlayRole.LOWER_THIRD, "Key Insight", 0L, 1_500_000L)),
      ),
      baseRevision = 0L,
    ).getOrThrow()

    // Live project untouched until Keep
    assertEquals("Beat 1", store.project.value.beats[0].script)
    assertEquals("Sharper hook", batch.afterProject.beats[0].script)

    val kept = store.keepPendingBatch("ai-1")
    assertTrue(kept is DispatchResult.Applied)
    assertEquals("Sharper hook", store.project.value.beats[0].script)
    assertEquals(1, store.project.value.beats[0].overlays.size)

    // One undo reverses the whole AI batch.
    store.undo()
    assertEquals("Beat 1", store.project.value.beats[0].script)
    assertTrue(store.project.value.beats[0].overlays.isEmpty())
  }

  @Test
  fun compilerSplitsAnchorAroundCutawayAndEmitsPipAndMusicBed() = runTest {
    val store = ProjectStore(fourBeatProject())
    val cut = Cutaway("cut-1", MediaRef("file:///broll.mp4", MediaKind.VIDEO, 2_000_000L), 500_000L, 1_000_000L)
    val pip = PipClip("pip-1", MediaRef("file:///pip.png", MediaKind.IMAGE, 2_000_000L), 250_000L, 1_000_000L)
    val music = MusicBed("bed-1", MediaRef("file:///music.wav", MediaKind.AUDIO, 5_000_000L), volume = 0.2f)

    val res = store.dispatch(
      listOf(
        ProjectCommand.AddCutaway("b2", cut),
        ProjectCommand.AddPipClip("b3", pip),
        ProjectCommand.SetMusicBed(music),
      ),
      baseRevision = 0L,
    )
    assertTrue(res is DispatchResult.Applied)

    val spec = CompositionCompiler.compile(store.project.value)
    assertEquals(8_000_000L, spec.totalDurationUs)
    assertTrue(spec.requiresMultiInputVideoGraph)
    // Beat 1 (1) + Beat 2 (anchor 0.5s + cutaway 1.0s + anchor 0.5s = 3) + Beat 3 (1) + Beat 4 (1) = 6 primary segments
    assertEquals(6, spec.primaryVideo.size)
    assertEquals(8_000_000L, spec.primaryVideo.sumOf { it.durationUs })
    assertEquals(8_000_000L, spec.pipVideo.sumOf { it.durationUs })
    assertEquals(8_000_000L, spec.voiceAudio.sumOf { it.durationUs })
    // Music bed 5s loops cleanly into 5s + 3s = 8s
    assertEquals(2, spec.musicBedAudio.size)
    assertEquals(8_000_000L, spec.musicBedAudio.sumOf { it.durationUs })
    assertFalse(spec.primaryVideo.any { it is VideoSegmentSpec.Gap })
  }
}
