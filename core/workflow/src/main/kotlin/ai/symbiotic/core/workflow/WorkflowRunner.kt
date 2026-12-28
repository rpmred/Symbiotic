package ai.symbiotic.core.workflow

import ai.symbiotic.core.contracts.mesh.Admission
import ai.symbiotic.core.contracts.mesh.AdmissionException
import ai.symbiotic.core.contracts.mesh.ArtifactRef
import ai.symbiotic.core.contracts.mesh.ArtifactStore
import ai.symbiotic.core.contracts.mesh.Digest
import ai.symbiotic.core.contracts.mesh.JobHandle
import ai.symbiotic.core.contracts.mesh.MeshClient
import ai.symbiotic.core.contracts.mesh.Operation
import ai.symbiotic.core.contracts.mesh.Outcome
import ai.symbiotic.core.contracts.mesh.PrivacyScope
import ai.symbiotic.core.contracts.mesh.RequestOptions
import ai.symbiotic.core.contracts.mesh.WorkflowHint
import ai.symbiotic.core.contracts.mesh.orThrow
import java.io.File
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.serialization.KSerializer
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json

@Serializable
data class WorkflowRecord(
  val id: String,
  val kind: String,
  /** What the workflow was started with, captured once so a restart cannot see newer state. */
  val inputJson: String,
  /** Results of steps that are not inference jobs, such as demuxing a clip. */
  val checkpoints: Map<String, String> = emptyMap(),
)

/** Remembers which workflows have not finished, so the application can start them again. */
class WorkflowLedger(private val dir: File) {
  init {
    check(dir.isDirectory || dir.mkdirs()) { "Cannot create $dir" }
  }

  @Synchronized
  fun save(record: WorkflowRecord) {
    val temp = dir.resolve("${name(record.id)}.tmp")
    temp.outputStream().use {
      it.write(Json.encodeToString(WorkflowRecord.serializer(), record).encodeToByteArray())
      it.fd.sync()
    }
    Files.move(temp.toPath(), file(record.id).toPath(), StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
  }

  @Synchronized
  fun load(id: String): WorkflowRecord? =
    file(id).takeIf { it.exists() }?.let { Json.decodeFromString(WorkflowRecord.serializer(), it.readText()) }

  @Synchronized
  fun unfinished(): List<WorkflowRecord> = dir.listFiles().orEmpty().filter { it.extension == "json" }
    .sortedBy { it.lastModified() }
    .mapNotNull { runCatching { Json.decodeFromString(WorkflowRecord.serializer(), it.readText()) }.getOrNull() }

  @Synchronized
  fun delete(id: String) {
    file(id).delete()
  }

  private fun name(id: String) = Digest.of(id).sha256Hex

  private fun file(id: String) = dir.resolve("${name(id)}.json")
}

/**
 * Runs suspend functions as workflows that survive process death. There is no graph engine: a
 * restarted workflow runs its code again, and each stage key finds the result that was committed.
 */
class WorkflowRunner(
  private val client: MeshClient,
  private val artifacts: ArtifactStore,
  private val ledger: WorkflowLedger,
) {
  /**
   * Runs [block], or continues it when [id] was started before. [input] is used only the first time.
   * A failure leaves the record in place so the workflow can be retried. Success removes it.
   */
  suspend fun <I : Any, R> run(
    id: String,
    kind: String,
    serializer: KSerializer<I>,
    input: I,
    refs: (I) -> List<ArtifactRef>,
    block: suspend WorkflowScope.(I) -> R,
  ): R {
    val record = ledger.load(id) ?: WorkflowRecord(id, kind, Json.encodeToString(serializer, input)).also { new ->
      refs(input).forEach { artifacts.retain(it, owner(id)) }
      ledger.save(new)
    }
    require(record.kind == kind) { "Workflow $id is a ${record.kind}, not a $kind" }
    val scope = WorkflowScope(id, client, artifacts, ledger, owner(id))
    val result = scope.block(Json.decodeFromString(serializer, record.inputJson))
    finish(id)
    return result
  }

  fun unfinished(): List<WorkflowRecord> = ledger.unfinished()

  /** Gives up on a workflow and frees what it held. */
  suspend fun finish(id: String) = withContext(NonCancellable) {
    ledger.delete(id)
    artifacts.release(owner(id))
  }

  private fun owner(id: String) = "workflow:$id"
}

class WorkflowScope internal constructor(
  val workflowId: String,
  private val client: MeshClient,
  val artifacts: ArtifactStore,
  private val ledger: WorkflowLedger,
  val owner: String,
) {
  /**
   * Runs one inference stage. Its key depends only on the workflow, the stage name and the input
   * digests, so running it again after a restart attaches to the committed result.
   */
  suspend fun <I : Any, D : Any, O : Any> stage(
    name: String,
    operation: Operation<I, D, O>,
    input: I,
    remainingStages: Int = 0,
    inlineScope: PrivacyScope = PrivacyScope.DEVICE_ONLY,
    onDelta: suspend (D) -> Unit = {},
  ): Outcome.Success<O> = coroutineScope {
    val inputJson = Json.encodeToString(operation.inputSerializer, input)
    val options = RequestOptions(
      callerId = CALLER,
      idempotencyKey = Digest.ofParts(
        workflowId, name, Digest.of(inputJson).sha256Hex, *operation.inputRefs(input).map { it.digest.sha256Hex }.toTypedArray(),
      ).sha256Hex,
      inlineScope = inlineScope,
      workflowHint = WorkflowHint(workflowId, remainingStages = remainingStages),
    )
    val job = submit(operation, input, options)
    try {
      val deltas = launch { job.deltas().collect { onDelta(it) } }
      val outcome = job.await()
      deltas.join()
      val success = outcome.orThrow()
      operation.outputRefs(success.value).forEach { artifacts.retain(it, owner) }
      success
    } catch (e: CancellationException) {
      withContext(NonCancellable) { job.cancel() }
      throw e
    }
  }

  /** Runs a step that is not an inference job once, and remembers its result. */
  suspend fun <T : Any> checkpoint(
    name: String,
    serializer: KSerializer<T>,
    refs: (T) -> List<ArtifactRef>,
    block: suspend () -> T,
  ): T {
    ledger.load(workflowId)?.checkpoints?.get(name)?.let { saved ->
      val value = Json.decodeFromString(serializer, saved)
      if (refs(value).all { artifacts.verify(it) != null }) return value
    }
    val value = block()
    refs(value).forEach { artifacts.retain(it, owner) }
    synchronized(ledger) {
      val record = checkNotNull(ledger.load(workflowId)) { "Workflow $workflowId has ended" }
      ledger.save(record.copy(checkpoints = record.checkpoints + (name to Json.encodeToString(serializer, value))))
    }
    return value
  }

  /** A full host is a reason to wait, not to fail a workflow that can resume at any time. */
  private suspend fun <I : Any, D : Any, O : Any> submit(
    operation: Operation<I, D, O>,
    input: I,
    options: RequestOptions,
  ): JobHandle<D, O> {
    var wait = 100L
    while (true) {
      when (val admission = client.submit(operation, input, options)) {
        is Admission.Accepted -> return admission.handle
        is Admission.Rejected -> throw AdmissionException(admission)
        is Admission.Overloaded -> {
          if (wait > MAX_WAIT_MS) throw AdmissionException(admission)
          delay(wait)
          wait *= 2
        }
      }
    }
  }

  private companion object {
    const val CALLER = "symbiotic.workflow"
    const val MAX_WAIT_MS = 10_000L
  }
}
