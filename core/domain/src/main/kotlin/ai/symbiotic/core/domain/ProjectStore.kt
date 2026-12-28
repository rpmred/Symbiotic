package ai.symbiotic.core.domain

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/**
 * One-Writer Store for the Symbiotic beat document (WeftCut + FableCut + Scarlet patterns).
 *
 * Invariants:
 * 1. Every mutation (UI gesture, LLM batch, finished Voicebox/ComfyUI/LocAvatar job) flows through [dispatch].
 * 2. Every batch is validated against [baseRevision] and applied whole-or-nothing.
 * 3. Every accepted dispatch bumps [Project.revision], pushes an immutable undo snapshot, and appends to [commandLog].
 * 4. AI suggestions enter as [PendingChangeBatch] entries with exact Before/After snapshots for Keep/Revise/Reject.
 */
class ProjectStore(
  initialProject: Project,
) {
  private val mutex = Mutex()
  private val undoStack = ArrayDeque<Project>()
  private val redoStack = ArrayDeque<Project>()
  private val logEntries = mutableListOf<CommandLogEntry>()

  private val _project = MutableStateFlow(initialProject)
  val project: StateFlow<Project> = _project.asStateFlow()

  private val _pendingChanges = MutableStateFlow<List<PendingChangeBatch>>(emptyList())
  val pendingChanges: StateFlow<List<PendingChangeBatch>> = _pendingChanges.asStateFlow()

  val canUndo: Boolean get() = undoStack.isNotEmpty()
  val canRedo: Boolean get() = redoStack.isNotEmpty()
  val commandLog: List<CommandLogEntry> get() = logEntries.toList()

  suspend fun dispatch(
    commands: List<ProjectCommand>,
    baseRevision: Long,
    origin: String = "ui",
  ): DispatchResult = mutex.withLock { applyLocked(commands, baseRevision, origin) }

  private fun applyLocked(commands: List<ProjectCommand>, baseRevision: Long, origin: String): DispatchResult {
    val current = _project.value
    if (baseRevision != current.revision) {
      return DispatchResult.Rejected(
        "Stale revision: batch expected rev $baseRevision but store is at rev ${current.revision}",
      )
    }
    if (commands.isEmpty()) {
      return DispatchResult.Rejected("Command batch is empty")
    }

    val applied = applyBatchPure(current, commands).getOrElse { err ->
      return DispatchResult.Rejected(err.message ?: "Invalid command batch")
    }

    val next = applied.copy(revision = current.revision + 1L)
    undoStack.addLast(current)
    redoStack.clear()
    logEntries.add(CommandLogEntry(resultingRevision = next.revision, origin = origin, commands = commands.toList()))
    _project.value = next
    return DispatchResult.Applied(next)
  }

  /** Proposes an AI-generated command batch for Scarlet Before/After review without mutating the live project yet. */
  suspend fun proposeAiBatch(
    id: String,
    origin: String,
    summary: String,
    commands: List<ProjectCommand>,
    baseRevision: Long,
  ): Result<PendingChangeBatch> = mutex.withLock {
    val current = _project.value
    if (baseRevision != current.revision) {
      return Result.failure(
        IllegalStateException("Stale AI batch: expected rev $baseRevision, current is ${current.revision}"),
      )
    }
    if (commands.isEmpty()) {
      return Result.failure(IllegalArgumentException("AI batch must contain at least one command"))
    }
    if (id.isBlank() || _pendingChanges.value.any { it.id == id }) {
      return Result.failure(IllegalArgumentException("Missing or duplicate batch id"))
    }
    val previewAfter = applyBatchPure(current, commands).getOrElse { return Result.failure(it) }
    val batch = PendingChangeBatch(
      id = id,
      origin = origin,
      summary = summary,
      baseRevision = baseRevision,
      commands = commands.toList(),
      beforeProject = current,
      afterProject = previewAfter.copy(revision = current.revision + 1L),
    )
    _pendingChanges.value = _pendingChanges.value + batch
    Result.success(batch)
  }

  /** Accepts a pending AI batch atomically as one undo step. */
  suspend fun keepPendingBatch(batchId: String): DispatchResult = mutex.withLock {
    val batch = _pendingChanges.value.firstOrNull { it.id == batchId && it.status == PendingChangeStatus.PENDING }
      ?: return DispatchResult.Rejected("Pending batch '$batchId' not found")
    val result = applyLocked(batch.commands, baseRevision = batch.baseRevision, origin = batch.origin)
    if (result is DispatchResult.Applied) {
      _pendingChanges.value = _pendingChanges.value.map {
        if (it.id == batchId) it.copy(status = PendingChangeStatus.KEPT) else it
      }
    }
    return result
  }

  suspend fun rejectPendingBatch(batchId: String) = mutex.withLock {
    _pendingChanges.value = _pendingChanges.value.map {
      if (it.id == batchId && it.status == PendingChangeStatus.PENDING) {
        it.copy(status = PendingChangeStatus.REJECTED)
      } else {
        it
      }
    }
  }

  suspend fun undo(): Project? = mutex.withLock { move(undoStack, redoStack, HistoryAction.UNDO) }

  suspend fun redo(): Project? = mutex.withLock { move(redoStack, undoStack, HistoryAction.REDO) }

  // Content can go back in time. A commit number must never be reused by a new branch.
  private fun move(from: ArrayDeque<Project>, to: ArrayDeque<Project>, action: HistoryAction): Project? {
    val snapshot = from.removeLastOrNull() ?: return null
    val current = _project.value
    to.addLast(current)
    val next = snapshot.copy(revision = current.revision + 1)
    logEntries.add(CommandLogEntry(next.revision, "history", emptyList(), action))
    _project.value = next
    return next
  }

  companion object {
    fun restore(initial: Project, log: List<CommandLogEntry>): ProjectStore {
      val store = ProjectStore(initial)
      for (entry in log) {
        require(entry.resultingRevision == store.project.value.revision + 1)
        when (entry.action) {
          HistoryAction.APPLY -> require(
            store.applyLocked(entry.commands, store.project.value.revision, entry.origin) is DispatchResult.Applied,
          )
          HistoryAction.UNDO -> requireNotNull(store.move(store.undoStack, store.redoStack, entry.action))
          HistoryAction.REDO -> requireNotNull(store.move(store.redoStack, store.undoStack, entry.action))
        }
      }
      return store
    }

    fun replay(initial: Project, log: List<CommandLogEntry>): Project = restore(initial, log).project.value

    fun applyBatchPure(start: Project, commands: List<ProjectCommand>): Result<Project> = runCatching {
      var state = start
      for (cmd in commands) {
        state = applySingleCommand(state, cmd)
      }
      state
    }

    private fun applySingleCommand(project: Project, command: ProjectCommand): Project {
      return when (command) {
        is ProjectCommand.SetMusicBed -> {
          command.musicBed?.let { bed ->
            require(bed.volume in 0f..1f) { "MusicBed volume must be in [0, 1]" }
            require(bed.sourceStartUs >= 0L && bed.sourceStartUs < bed.media.durationUs) {
              "MusicBed sourceStartUs out of bounds"
            }
          }
          project.copy(musicBed = command.musicBed)
        }
        is ProjectCommand.SetScript -> updateBeat(project, command.beatId) { it.copy(script = command.script) }
        is ProjectCommand.SetBeatVoice -> updateBeat(project, command.beatId) { beat ->
          val updated = beat.copy(voice = command.voice)
          validateBeatClips(updated)
          updated
        }
        is ProjectCommand.SetBeatAnchor -> updateBeat(project, command.beatId) { beat ->
          val updated = beat.copy(anchor = command.anchor)
          validateBeatClips(updated)
          updated
        }
        is ProjectCommand.AddCutaway -> updateBeat(project, command.beatId) { beat ->
          require(beat.cutaways.none { it.id == command.cutaway.id }) { "Duplicate cutaway id '${command.cutaway.id}'" }
          val nextCutaways = (beat.cutaways + command.cutaway).sortedBy { it.offsetInBeatUs }
          val updated = beat.copy(cutaways = nextCutaways)
          validateBeatClips(updated)
          updated
        }
        is ProjectCommand.TrimCutaway -> updateBeat(project, command.beatId) { beat ->
          require(beat.cutaways.any { it.id == command.cutawayId }) { "Cutaway '${command.cutawayId}' not found" }
          val nextCutaways = beat.cutaways.map { c ->
            if (c.id == command.cutawayId) {
              c.copy(
                offsetInBeatUs = command.offsetInBeatUs,
                durationUs = command.durationUs,
                sourceStartUs = command.sourceStartUs,
              )
            } else {
              c
            }
          }.sortedBy { it.offsetInBeatUs }
          val updated = beat.copy(cutaways = nextCutaways)
          validateBeatClips(updated)
          updated
        }
        is ProjectCommand.RemoveCutaway -> updateBeat(project, command.beatId) { beat ->
          require(beat.cutaways.any { it.id == command.cutawayId }) { "Cutaway '${command.cutawayId}' not found" }
          beat.copy(cutaways = beat.cutaways.filterNot { it.id == command.cutawayId })
        }
        is ProjectCommand.AddPipClip -> updateBeat(project, command.beatId) { beat ->
          require(beat.pipClips.none { it.id == command.pip.id }) { "Duplicate PiP id '${command.pip.id}'" }
          val nextPips = (beat.pipClips + command.pip).sortedBy { it.offsetInBeatUs }
          val updated = beat.copy(pipClips = nextPips)
          validateBeatClips(updated)
          updated
        }
        is ProjectCommand.RemovePipClip -> updateBeat(project, command.beatId) { beat ->
          require(beat.pipClips.any { it.id == command.pipId }) { "PiP '${command.pipId}' not found" }
          beat.copy(pipClips = beat.pipClips.filterNot { it.id == command.pipId })
        }
        is ProjectCommand.AddOverlay -> updateBeat(project, command.beatId) { beat ->
          require(beat.overlays.none { it.id == command.overlay.id }) { "Duplicate overlay id '${command.overlay.id}'" }
          require(command.overlay.offsetInBeatUs >= 0L && command.overlay.durationUs > 0L) {
            "Overlay timing must be non-negative with positive duration"
          }
          beat.copy(overlays = (beat.overlays + command.overlay).sortedBy { it.offsetInBeatUs })
        }
        is ProjectCommand.MoveOverlay -> updateBeat(project, command.beatId) { beat ->
          require(beat.overlays.any { it.id == command.overlayId }) { "Overlay '${command.overlayId}' not found" }
          require(command.offsetInBeatUs >= 0L && command.durationUs > 0L) { "Invalid overlay timing" }
          beat.copy(
            overlays = beat.overlays.map { o ->
              if (o.id == command.overlayId) {
                o.copy(
                  offsetInBeatUs = command.offsetInBeatUs,
                  durationUs = command.durationUs,
                  centerX = command.centerX,
                  centerY = command.centerY,
                )
              } else {
                o
              }
            }.sortedBy { it.offsetInBeatUs },
          )
        }
        is ProjectCommand.RemoveOverlay -> updateBeat(project, command.beatId) { beat ->
          require(beat.overlays.any { it.id == command.overlayId }) { "Overlay '${command.overlayId}' not found" }
          beat.copy(overlays = beat.overlays.filterNot { it.id == command.overlayId })
        }
        is ProjectCommand.SetCaptionStyle -> updateBeat(project, command.beatId) { it.copy(captions = command.style) }
      }
    }

    private fun updateBeat(project: Project, beatId: String, transform: (Beat) -> Beat): Project {
      val idx = project.beats.indexOfFirst { it.id == beatId }
      require(idx >= 0) { "Beat '$beatId' not found" }
      val nextBeats = project.beats.toMutableList()
      nextBeats[idx] = transform(nextBeats[idx])
      return project.copy(beats = nextBeats)
    }

    private fun validateBeatClips(beat: Beat) {
      val beatDur = beat.durationUs
      var prevCutawayEnd = 0L
      for (c in beat.cutaways.sortedBy { it.offsetInBeatUs }) {
        require(c.offsetInBeatUs >= 0L && c.durationUs > 0L) { "Cutaway '${c.id}' has invalid timing" }
        require(c.sourceStartUs >= 0L && c.sourceStartUs + c.durationUs <= c.media.durationUs) {
          "Cutaway '${c.id}' trim exceeds media duration (${c.media.durationUs} us)"
        }
        require(c.offsetInBeatUs >= prevCutawayEnd) { "Cutaway '${c.id}' overlaps an earlier cutaway in beat '${beat.id}'" }
        if (beatDur > 0L) {
          require(c.endInBeatUs <= beatDur) { "Cutaway '${c.id}' exceeds beat duration ($beatDur us)" }
        }
        prevCutawayEnd = c.endInBeatUs
      }

      var prevPipEnd = 0L
      for (p in beat.pipClips.sortedBy { it.offsetInBeatUs }) {
        require(p.offsetInBeatUs >= 0L && p.durationUs > 0L) { "PiP '${p.id}' has invalid timing" }
        require(p.sourceStartUs >= 0L && p.sourceStartUs + p.durationUs <= p.media.durationUs) {
          "PiP '${p.id}' trim exceeds media duration"
        }
        require(p.scaleX > 0f && p.scaleY > 0f && p.alpha in 0f..1f) { "PiP '${p.id}' has invalid geometry/alpha" }
        require(p.offsetInBeatUs >= prevPipEnd) { "PiP '${p.id}' overlaps an earlier PiP clip in beat '${beat.id}'" }
        if (beatDur > 0L) {
          require(p.endInBeatUs <= beatDur) { "PiP '${p.id}' exceeds beat duration ($beatDur us)" }
        }
        prevPipEnd = p.endInBeatUs
      }
    }
  }
}
