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
 * 1. Every mutation (UI gesture, LLM batch, finished Voicebox/ComfyUI/LocAvatar job) flows through this store.
 * 2. Every batch is validated against its base revision and applied whole-or-nothing.
 * 3. Every accepted change, including undo and redo, gets a new, higher [Project.revision] and a [commandLog] entry.
 * 4. AI suggestions enter as [PendingChangeBatch] or [EditProposal] entries and wait for review.
 * 5. A change is saved before it becomes visible.
 */
class ProjectStore(
  initial: ProjectSnapshot,
  private val persistence: ProjectPersistence? = null,
) {
  constructor(initialProject: Project) : this(ProjectSnapshot(initialProject))

  private val mutex = Mutex()

  @Volatile
  private var state = initial

  private val _project = MutableStateFlow(initial.project)
  val project: StateFlow<Project> = _project.asStateFlow()

  private val _pendingChanges = MutableStateFlow(initial.pending)
  val pendingChanges: StateFlow<List<PendingChangeBatch>> = _pendingChanges.asStateFlow()

  private val _proposals = MutableStateFlow(initial.proposals)
  val proposals: StateFlow<List<EditProposal>> = _proposals.asStateFlow()

  val canUndo: Boolean get() = state.undo.isNotEmpty()
  val canRedo: Boolean get() = state.redo.isNotEmpty()
  val commandLog: List<CommandLogEntry> get() = state.log

  suspend fun dispatch(
    commands: List<ProjectCommand>,
    baseRevision: Long,
    origin: String = "ui",
  ): DispatchResult = mutex.withLock { apply(state, commands, baseRevision, origin) }

  /** Proposes an AI-generated command batch for Scarlet Before/After review without mutating the live project yet. */
  suspend fun proposeAiBatch(
    id: String,
    origin: String,
    summary: String,
    commands: List<ProjectCommand>,
    baseRevision: Long,
  ): Result<PendingChangeBatch> = mutex.withLock {
    val current = state.project
    if (baseRevision != current.revision) {
      return Result.failure(
        IllegalStateException("Stale AI batch: expected rev $baseRevision, current is ${current.revision}"),
      )
    }
    if (commands.isEmpty()) {
      return Result.failure(IllegalArgumentException("AI batch must contain at least one command"))
    }
    val previewAfter = applyBatchPure(current, commands).getOrElse { return Result.failure(it) }
    val batch = PendingChangeBatch(
      id = id,
      origin = origin,
      summary = summary,
      baseRevision = baseRevision,
      commands = commands,
      beforeProject = current,
      afterProject = previewAfter.copy(revision = current.revision + 1L),
    )
    commit(state.copy(pending = state.pending + batch))
    Result.success(batch)
  }

  /** Accepts a pending AI batch atomically as one undo step. */
  suspend fun keepPendingBatch(batchId: String): DispatchResult = mutex.withLock {
    val batch = state.pending.firstOrNull { it.id == batchId && it.status == PendingChangeStatus.PENDING }
      ?: return DispatchResult.Rejected("Pending batch '$batchId' not found")
    val kept = state.pending.map { if (it.id == batchId) it.copy(status = PendingChangeStatus.KEPT) else it }
    apply(state.copy(pending = kept), batch.commands, batch.baseRevision, batch.origin)
  }

  suspend fun rejectPendingBatch(batchId: String) = mutex.withLock {
    commit(
      state.copy(
        pending = state.pending.map {
          if (it.id == batchId && it.status == PendingChangeStatus.PENDING) {
            it.copy(status = PendingChangeStatus.REJECTED)
          } else {
            it
          }
        },
      ),
    )
  }

  /**
   * Files a model's proposal for review. A proposal whose beat has changed is parked as a conflict.
   * Filing the same job's result again returns the stored proposal.
   */
  suspend fun submitProposal(proposal: EditProposal): Result<EditProposal> = mutex.withLock {
    state.proposals.firstOrNull { it.provenance.jobId == proposal.provenance.jobId }?.let { return Result.success(it) }
    val current = state.project
    val problem = when {
      proposal.projectId != current.id -> "The proposal is for project '${proposal.projectId}'"
      proposal.commands.isEmpty() -> "The proposal has no commands"
      proposal.commands.any { it.targetBeatId != proposal.beatId } -> "The proposal edits more than beat '${proposal.beatId}'"
      proposal.baseRevision > current.revision -> "The proposal is based on a revision that does not exist"
      else -> null
    }
    if (problem != null) return Result.failure(IllegalArgumentException(problem))
    val matches = proposal.matches(current)
    if (matches) applyBatchPure(current, proposal.commands).onFailure { return Result.failure(it) }
    val filed = proposal.copy(status = if (matches) ProposalStatus.PENDING else ProposalStatus.CONFLICTED)
    commit(state.copy(proposals = state.proposals + filed))
    Result.success(filed)
  }

  /**
   * Applies a proposal as one undo step. If its beat changed meanwhile, the proposal becomes a
   * conflict and the newer text stays. [overwriteConflict] is the user's explicit choice to apply it anyway.
   */
  suspend fun acceptProposal(proposalId: String, overwriteConflict: Boolean = false): DispatchResult = mutex.withLock {
    val current = state
    val proposal = current.proposals.firstOrNull { it.id == proposalId }
      ?: return DispatchResult.Rejected("Proposal '$proposalId' not found")
    val jobId = proposal.provenance.jobId
    if (current.log.any { it.jobId == jobId }) return DispatchResult.AlreadyApplied(current.project)
    if (proposal.status == ProposalStatus.REJECTED) return DispatchResult.Rejected("Proposal '$proposalId' was rejected")
    if (!proposal.matches(current.project) && !overwriteConflict) {
      val parked = proposal.copy(status = ProposalStatus.CONFLICTED)
      if (parked != proposal) commit(current.with(parked))
      return DispatchResult.Conflict(parked)
    }
    apply(
      current.with(proposal.copy(status = ProposalStatus.ACCEPTED)),
      proposal.commands, current.project.revision, "proposal:${proposal.provenance.pluginId}", jobId,
    )
  }

  suspend fun rejectProposal(proposalId: String) = mutex.withLock {
    val proposal = state.proposals.firstOrNull { it.id == proposalId && it.status != ProposalStatus.ACCEPTED }
    if (proposal != null) commit(state.with(proposal.copy(status = ProposalStatus.REJECTED)))
  }

  suspend fun undo(): Project? = mutex.withLock {
    if (state.undo.isEmpty()) return null
    commit(stepBack(state))
    state.project
  }

  suspend fun redo(): Project? = mutex.withLock {
    if (state.redo.isEmpty()) return null
    commit(stepForward(state))
    state.project
  }

  /** Validates and commits [commands] on top of [base], which may already hold a matching status change. */
  private fun apply(
    base: ProjectSnapshot,
    commands: List<ProjectCommand>,
    baseRevision: Long,
    origin: String,
    jobId: String? = null,
  ): DispatchResult {
    val current = base.project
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
    val entry = CommandLogEntry(next.revision, origin, commands, LogKind.EDIT, jobId)
    commit(base.copy(project = next, undo = base.undo + current, redo = emptyList(), log = base.log + entry))
    return DispatchResult.Applied(next)
  }

  private fun commit(next: ProjectSnapshot) {
    persistence?.save(next)
    state = next
    _project.value = next.project
    _pendingChanges.value = next.pending
    _proposals.value = next.proposals
  }

  /** The revision may have moved because of other beats. Only this beat's content decides. */
  private fun EditProposal.matches(project: Project): Boolean =
    project.beats.firstOrNull { it.id == beatId }?.digest() == baseBeatDigest

  private fun ProjectSnapshot.with(proposal: EditProposal) =
    copy(proposals = proposals.map { if (it.id == proposal.id) proposal else it })

  companion object {
    private fun stepBack(from: ProjectSnapshot): ProjectSnapshot {
      val revision = from.project.revision + 1L
      return from.copy(
        project = from.undo.last().copy(revision = revision),
        undo = from.undo.dropLast(1),
        redo = from.redo + from.project,
        log = from.log + CommandLogEntry(revision, "undo", emptyList(), LogKind.UNDO),
      )
    }

    private fun stepForward(from: ProjectSnapshot): ProjectSnapshot {
      val revision = from.project.revision + 1L
      return from.copy(
        project = from.redo.last().copy(revision = revision),
        undo = from.undo + from.project,
        redo = from.redo.dropLast(1),
        log = from.log + CommandLogEntry(revision, "redo", emptyList(), LogKind.REDO),
      )
    }

    /** Rebuilds the exact [Project] state deterministically by replaying [log] from [initial]. */
    fun replay(initial: Project, log: List<CommandLogEntry>): Project = restore(initial, log).project.value

    fun restore(initial: Project, log: List<CommandLogEntry>): ProjectStore {
      var state = ProjectSnapshot(initial)
      for (entry in log) {
        state = when (entry.kind) {
          LogKind.UNDO -> stepBack(state)
          LogKind.REDO -> stepForward(state)
          LogKind.EDIT -> state.copy(
            project = applyBatchPure(state.project, entry.commands).getOrThrow().copy(revision = entry.resultingRevision),
            undo = state.undo + state.project,
            redo = emptyList(),
          )
        }
      }
      return ProjectStore(state.copy(log = log.toList()))
    }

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
