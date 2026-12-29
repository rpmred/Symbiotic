package ai.symbiotic.core.host

import ai.symbiotic.core.contracts.mesh.Admission
import ai.symbiotic.core.contracts.mesh.ArtifactRef
import ai.symbiotic.core.contracts.mesh.ArtifactStore
import ai.symbiotic.core.contracts.mesh.CancelDisposition
import ai.symbiotic.core.contracts.mesh.Digest
import ai.symbiotic.core.contracts.mesh.ExecutionLocation
import ai.symbiotic.core.contracts.mesh.FailureCode
import ai.symbiotic.core.contracts.mesh.JobHandle
import ai.symbiotic.core.contracts.mesh.JobId
import ai.symbiotic.core.contracts.mesh.JobMilestone
import ai.symbiotic.core.contracts.mesh.JobState
import ai.symbiotic.core.contracts.mesh.LiveSessionSpec
import ai.symbiotic.core.contracts.mesh.MeshClient
import ai.symbiotic.core.contracts.mesh.Operation
import ai.symbiotic.core.contracts.mesh.Outcome
import ai.symbiotic.core.contracts.mesh.OverloadScope
import ai.symbiotic.core.contracts.mesh.PersistenceClass
import ai.symbiotic.core.contracts.mesh.PrivacyScope
import ai.symbiotic.core.contracts.mesh.Receipt
import ai.symbiotic.core.contracts.mesh.RejectionCode
import ai.symbiotic.core.contracts.mesh.RequestOptions
import ai.symbiotic.core.contracts.mesh.SessionAdmission
import ai.symbiotic.core.contracts.mesh.SessionOptions
import ai.symbiotic.core.contracts.mesh.StandardOperations
import ai.symbiotic.core.spi.ArtifactAccess
import ai.symbiotic.core.spi.CancelSignal
import ai.symbiotic.core.spi.InventorySource
import ai.symbiotic.core.spi.LoadConfig
import ai.symbiotic.core.spi.PluginResult
import ai.symbiotic.core.spi.ReapablePlugin
import ai.symbiotic.core.spi.RuntimePlugin
import java.io.InputStream
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.launch
import kotlinx.coroutines.selects.onTimeout
import kotlinx.coroutines.selects.select
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.Json

/**
 * The only component that admits, schedules and runs inference. Jobs, live sessions, retries and
 * peer handoffs all pass through the same checks and the same [SlotArbiter].
 */
class InferenceHost(
  private val artifacts: ArtifactStore,
  private val journal: JobJournal,
  plugins: List<RuntimePlugin>,
  inventories: List<InventorySource>,
  private val profiles: DeviceProfiles,
  private val provisioner: BundleProvisioner? = null,
  private val config: HostConfig = HostConfig(),
  private val clock: MeshClock = MeshClock.SYSTEM,
  private val evidence: EvidenceSink = EvidenceSink {},
  private val memoryBytes: () -> Long? = { null },
  operations: List<Operation<*, *, *>> = StandardOperations.all,
  /** Built-in session pipelines whose stages are ordinary jobs, given this host as their client. */
  pipelines: (MeshClient) -> List<RuntimePlugin> = { emptyList() },
  dispatcher: CoroutineDispatcher = Dispatchers.IO,
) : MeshClient {
  @Volatile
  var schedulerMode: SchedulerMode = SchedulerMode.PRIORITY

  @Volatile
  private var coResidencyEnabled = true

  private val scope = CoroutineScope(SupervisorJob() + dispatcher)
  private val operationsById = operations.associateBy { it.id }
  private val coResident = { a: ModelKey, b: ModelKey -> coResidencyEnabled && profiles.coResident(a, b) }

  /** Two models that [measurePair] is trying together. Only that trial may load them at once. */
  @Volatile
  private var trial: Set<ModelKey> = emptySet()
  private val residency = ResidencyManager(clock) { a, b -> coResident(a, b) || trial == setOf(a, b) }
  private val arbiter = SlotArbiter(clock, { schedulerMode }, coResident, residency::isWarm)
  private val allPlugins = plugins + pipelines(this)
  private val resolver = ProviderResolver(allPlugins, inventories, profiles, residency::isWarm, clock)
  private val sessions = LiveSessionRunner(scope, artifacts, resolver, arbiter, residency, profiles, config, clock, evidence)

  private val admission = Mutex()
  private val running = ConcurrentHashMap<JobId, ActiveJob<*, *, *>>()
  private val sequences = ConcurrentHashMap<JobId, MutableStateFlow<Long>>()
  private var recovery: kotlinx.coroutines.Job? = null

  @Volatile
  private var stopped = false

  // ---- Public API ------------------------------------------------------------------------------

  /** Reconciles jobs the last process left unfinished. Call once, when the process starts. */
  suspend fun start() = admission.withLock {
    for (record in journal.unfinished()) {
      if (running.containsKey(record.id)) continue
      val operation = operationsById[record.operationId]
      val input = record.inputJson
      if (operation == null || input == null || record.options.persistence == PersistenceClass.PROCESS_BOUND) {
        journal.transition(
          record.id, JobState.FAILED, clock.nowMs(), record.attempt, "The process ended before the job did",
          StoredOutcome(failure = FailureCode.INTERRUPTED, message = "The process ended before the job did", transient = true),
        )
        artifacts.release(inputOwner(record.id))
      } else {
        resume(operation, record, input)
      }
    }
  }

  override suspend fun <I : Any, D : Any, O : Any> submit(
    operation: Operation<I, D, O>,
    input: I,
    options: RequestOptions,
  ): Admission<D, O> {
    if (stopped) return Admission.Rejected(RejectionCode.HOST_STOPPED, "The host is shutting down")
    if (operationsById[operation.id] !== operation) {
      return Admission.Rejected(RejectionCode.UNSUPPORTED_OPERATION, "Unknown operation ${operation.id}")
    }
    operation.inputProblem(input)?.let { return Admission.Rejected(RejectionCode.INVALID_INPUT, it) }
    val inputJson = Json.encodeToString(operation.inputSerializer, input)
    if (inputJson.length > config.maxInlineInputBytes) {
      return Admission.Rejected(RejectionCode.INVALID_INPUT, "Store large payloads as artifacts instead of inline")
    }
    val refs = operation.inputRefs(input).distinct()
    refs.firstOrNull { artifacts.verify(it) == null }?.let {
      return Admission.Rejected(RejectionCode.UNKNOWN_ARTIFACT, "Artifact ${it.digest.short} is unknown or was altered")
    }
    val effective = PrivacyScope.strictest(refs.map { it.privacyScope } + options.inlineScope)
    if (effective == PrivacyScope.DEVICE_ONLY && ExecutionLocation.ON_DEVICE !in options.allowedLocations) {
      return Admission.Rejected(RejectionCode.PRIVACY_VIOLATION, "The data is limited to this device")
    }
    if (options.deadlineMs?.let { it <= clock.nowMs() } == true) {
      return Admission.Rejected(RejectionCode.DEADLINE_PASSED, "The deadline has already passed")
    }
    val payload = Digest.ofParts(
      operation.id, inputJson, effective.name, options.allowedLocations.joinToString(),
      options.modelPin?.bundleDigest?.sha256Hex.orEmpty(), options.modelPin?.pluginId.orEmpty(),
    )

    return admission.withLock {
      val existing = journal.find(options.callerId, options.idempotencyKey)
      if (existing != null) {
        if (existing.payloadDigest != payload) {
          return@withLock Admission.Rejected(
            RejectionCode.IDEMPOTENCY_CONFLICT, "Key ${options.idempotencyKey} was used with a different payload",
          )
        }
        attach(operation, existing)?.let { return@withLock Admission.Accepted(it, attached = true) }
      }
      val bytes = refs.sumOf { it.byteSize } + inputJson.length
      overload(options.callerId, bytes)?.let { return@withLock it }

      // A job that ended without a result is reopened under its own id, keeping its history.
      val id = existing?.id ?: JobId(UUID.randomUUID().toString())
      val record = JobRecord(id, payload, operation.id, inputJson, options, JobState.ACCEPTED, existing?.attempt ?: 0, null)
      refs.forEach { artifacts.retain(it, inputOwner(id)) }
      val job = ActiveJob(operation, input, record, refs, effective, bytes)
      running[id] = job
      publish(journal.accept(record, clock.nowMs()))
      scope.launch { job.run() }
      Admission.Accepted(job, attached = false)
    }
  }

  override suspend fun <Cfg : Any, InPkt : Any, OutPkt : Any> openSession(
    spec: LiveSessionSpec<Cfg, InPkt, OutPkt>,
    config: Cfg,
    options: SessionOptions,
  ): SessionAdmission<InPkt, OutPkt> {
    if (stopped) return SessionAdmission.Rejected(RejectionCode.HOST_STOPPED, "The host is shutting down")
    return sessions.open(spec, config, options)
  }

  /** The caller's own view of a job that may have been started by an earlier process. */
  suspend fun milestones(id: JobId, afterSeq: Long = 0): List<JobMilestone> = journal.milestones(id, afterSeq)

  /**
   * Makes [digest] the default for [operationId] once it has loaded and passed its smoke check.
   * Until then, and after any failure, the previous default stays in place.
   */
  suspend fun activate(operationId: String, digest: Digest): Result<Unit> = runCatching {
    val query = RouteQuery(
      operationId, session = false, PrivacyScope.DEVICE_ONLY, listOf(ExecutionLocation.ON_DEVICE),
      ai.symbiotic.core.contracts.mesh.ModelPin(digest), deadlineMs = null,
    )
    val route = resolver.resolve(query)
    val provider = route.providers.firstOrNull() ?: error(route.rejected.joinToString("; ").ifEmpty { "Not installed" })
    val operation = operationsById.getValue(operationId)
    val permit = arbiter.acquire(slotRequest(provider, operation, "symbiotic.activation", null))
    try {
      // Test a fresh load, not a copy that was already warm.
      residency.retire(provider.key)
      loadChecked(provider, LoadConfig()).release()
    } finally {
      permit.release()
    }
    profiles.setDefault(operationId, digest)
  }

  /**
   * Loads two installed models together, runs both at the same time and records the memory they took.
   * Afterwards they may stay loaded side by side. A wrong answer, a failed load or a memory warning
   * during the trial leaves the pair forbidden.
   */
  suspend fun measurePair(operationId: String, first: Digest, second: Digest): Result<CoResidentPair> = runCatching {
    require(first != second) { "A pair needs two models" }
    val providers = listOf(first, second).map { digest ->
      val route = resolver.resolve(
        RouteQuery(
          operationId, session = false, PrivacyScope.DEVICE_ONLY, listOf(ExecutionLocation.ON_DEVICE),
          ai.symbiotic.core.contracts.mesh.ModelPin(digest), deadlineMs = null,
        ),
      )
      route.providers.firstOrNull() ?: error(route.rejected.joinToString("; ").ifEmpty { "Not installed" })
    }
    val checks = providers.map { checkNotNull(it.bundle.manifest?.smokeCheck) { "${it.bundle.displayName} has no smoke check" } }
    val keys = providers.map { it.key }
    // The heavy slot keeps every other model out during the trial.
    val permit = arbiter.acquire(slotRequest(providers[0], operationsById.getValue(operationId), "symbiotic.pair", null))
    val leases = mutableListOf<ResidencyManager.Lease>()
    var passed = false
    try {
      residency.evictIdle()
      check(coResidencyEnabled) { "The device is short of memory or too warm" }
      trial = keys.toSet()
      providers.forEach { leases += loadChecked(it, LoadConfig()) }
      coroutineScope {
        leases.zip(checks).map { (lease, check) -> async { SmokeRunner.problemWith(lease.model, check) } }
          .awaitAll().firstOrNull { it != null }?.let { error(it) }
      }
      val used = checkNotNull(memoryBytes()) { "Memory cannot be measured on this device" }
      check(coResidencyEnabled) { "The device ran short of memory or became too warm" }
      passed = true
      CoResidentPair(keys[0], keys[1], used).also { profiles.allowCoResidency(it) }
    } finally {
      withContext(NonCancellable) {
        leases.forEach { it.release() }
        if (!passed) keys.forEach { residency.retire(it) }
        trial = emptySet()
        permit.release()
      }
    }
  }

  /** Stops routing to a bundle, waits for its running work, then unloads and deletes it. */
  suspend fun removeBundle(digest: Digest) {
    resolver.setRetired(digest, true)
    try {
      val keys = allPlugins.map { ModelKey(it.pluginId, digest) }
      keys.forEach { residency.retire(it) }
      while (arbiter.activeKeys().any { it in keys } || residency.residentKeys().any { it in keys }) {
        keys.forEach { residency.retire(it) }
        delay(DRAIN_POLL_MS)
      }
      operationsById.keys.filter { profiles.defaultFor(it) == digest }.forEach { profiles.setDefault(it, null) }
      provisioner?.remove(digest)
    } finally {
      resolver.setRetired(digest, false)
    }
  }

  /** Reacts to memory trims and thermal status. Co-residency returns only after a sustained recovery. */
  @Synchronized
  fun onPressure(pressure: Pressure) {
    recovery?.cancel()
    if (pressure == Pressure.NORMAL) {
      if (!coResidencyEnabled) {
        recovery = scope.launch {
          delay(config.pressureRecoveryMs)
          coResidencyEnabled = true
          arbiter.reevaluate()
        }
      }
    } else {
      coResidencyEnabled = false
      scope.launch { residency.evictIdle() }
    }
  }

  suspend fun evictIdleModels(): Int = residency.evictIdle()

  fun residentModels(): Set<ModelKey> = residency.residentKeys()

  fun queuedJobs(): Int = arbiter.queued()

  /** Deletes finished jobs past their retention and the artifacts only they referenced. */
  suspend fun collectGarbage(): Long {
    journal.prune(clock.nowMs() - config.receiptRetentionMs).forEach {
      artifacts.release(outputOwner(it))
      sequences.remove(it)
    }
    return artifacts.sweep()
  }

  /** Explains what would run a request right now, for diagnostics. */
  suspend fun explain(operationId: String, scope: PrivacyScope, locations: List<ExecutionLocation>): Route =
    resolver.resolve(RouteQuery(operationId, session = false, scope, locations, pin = null, deadlineMs = null))

  suspend fun stop() {
    stopped = true
    sessions.closeAll()
    running.values.toList().forEach { it.cancel() }
    withTimeoutOrNull(config.cancelGraceMs * 2) { running.values.toList().forEach { it.awaitCompletion() } }
    residency.evictIdle()
    scope.cancel()
  }

  // ---- Admission -------------------------------------------------------------------------------

  private suspend fun <I : Any, D : Any, O : Any> attach(
    operation: Operation<I, D, O>,
    record: JobRecord,
  ): JobHandle<D, O>? {
    @Suppress("UNCHECKED_CAST") // The payload digest covers the operation id, so the types match.
    running[record.id]?.let { return it as JobHandle<D, O> }
    val outcome = record.outcome?.toOutcome(operation) as? Outcome.Success<O> ?: return null
    // A result whose payload was reclaimed is no result. Run it again.
    if (outcome.receipt.outputRefs.any { artifacts.verify(it) == null }) return null
    return FinishedJob(record.id, outcome)
  }

  private fun overload(callerId: String, bytes: Long): Admission.Overloaded? {
    val all = running.values
    val mine = all.filter { it.record.options.callerId == callerId }
    return when {
      mine.size >= config.maxPendingPerCaller ->
        Admission.Overloaded(OverloadScope.CALLER_COUNT, config.maxPendingPerCaller.toLong())
      all.size >= config.maxPending -> Admission.Overloaded(OverloadScope.GLOBAL_COUNT, config.maxPending.toLong())
      mine.sumOf { it.bytes } + bytes > config.maxPendingBytesPerCaller ->
        Admission.Overloaded(OverloadScope.CALLER_BYTES, config.maxPendingBytesPerCaller)
      all.sumOf { it.bytes } + bytes > config.maxPendingBytes ->
        Admission.Overloaded(OverloadScope.GLOBAL_BYTES, config.maxPendingBytes)
      else -> null
    }
  }

  private suspend fun <I : Any, D : Any, O : Any> resume(operation: Operation<I, D, O>, record: JobRecord, json: String) {
    val input = Json.decodeFromString(operation.inputSerializer, json)
    val refs = operation.inputRefs(input).distinct()
    val effective = PrivacyScope.strictest(refs.map { it.privacyScope } + record.options.inlineScope)
    val job = ActiveJob(operation, input, record, refs, effective, refs.sumOf { it.byteSize } + json.length)
    running[record.id] = job
    publish(journal.transition(record.id, JobState.ACCEPTED, clock.nowMs(), record.attempt, "Resumed after a restart"))
    scope.launch { job.run() }
  }

  private fun publish(milestone: JobMilestone) {
    sequences.getOrPut(milestone.jobId) { MutableStateFlow(0) }.value = milestone.seq
  }

  private fun replayMilestones(id: JobId, afterSeq: Long): Flow<JobMilestone> = flow {
    var last = afterSeq
    while (true) {
      val live = running.containsKey(id)
      val batch = journal.milestones(id, last)
      batch.forEach { emit(it) }
      batch.lastOrNull()?.let { last = it.seq }
      if (batch.isEmpty() && !live) return@flow
      if (live) sequences.getOrPut(id) { MutableStateFlow(last) }.first { it > last || !running.containsKey(id) }
    }
  }

  // ---- Execution -------------------------------------------------------------------------------

  private fun slotRequest(
    provider: Provider,
    operation: Operation<*, *, *>,
    callerId: String,
    options: RequestOptions?,
    enqueuedAtMs: Long = clock.nowMs(),
  ) = SlotRequest(
    key = provider.key,
    slotClass = operation.slotClass,
    local = provider.plugin.location == ExecutionLocation.ON_DEVICE,
    hasWeights = provider.bundle.footprintBytes > 0,
    callerId = callerId,
    priority = options?.priority ?: ai.symbiotic.core.contracts.mesh.JobPriority.NORMAL,
    // A stage of a deadline-bound workflow leaves room for the stages after it.
    deadlineMs = listOfNotNull(
      options?.deadlineMs,
      options?.workflowHint?.let { hint ->
        hint.workflowDeadlineMs?.minus(hint.remainingStages * resolver.expectedMs(provider.key, operation.id))
      },
    ).minOrNull(),
    expectedMs = resolver.expectedMs(provider.key, operation.id),
    enqueuedAtMs = enqueuedAtMs,
  )

  /** Loads a model and, the first time on this device build, proves it answers its smoke check. */
  private suspend fun loadChecked(provider: Provider, loadConfig: LoadConfig): ResidencyManager.Lease {
    val lease = residency.acquire(provider.plugin, provider.bundle, loadConfig)
    try {
      if (!lease.warm) profiles.recordLoad(lease.key, lease.coldLoadMs)
      val check = provider.bundle.manifest?.smokeCheck
      if (check != null && profiles.profile(lease.key).usable != true) {
        SmokeRunner.problemWith(lease.model, check)?.let { problem ->
          profiles.recordUnusable(lease.key, problem)
          throw SmokeCheckFailed(problem)
        }
        profiles.recordUsable(lease.key, lease.model.actualBackend)
      }
      return lease
    } catch (e: Throwable) {
      withContext(NonCancellable) {
        lease.release()
        residency.retire(lease.key)
      }
      throw e
    }
  }

  private inner class ActiveJob<I : Any, D : Any, O : Any>(
    val operation: Operation<I, D, O>,
    val input: I,
    val record: JobRecord,
    val refs: List<ArtifactRef>,
    val effectiveScope: PrivacyScope,
    val bytes: Long,
  ) : JobHandle<D, O> {
    override val id: JobId = record.id
    private val deltas = DeltaLog<D>(config.deltaWindow)
    private val outcome = CompletableDeferred<Outcome<O>>()
    private val cancelRequested = CompletableDeferred<Unit>()
    private val startedAtMs = clock.nowMs()
    private var attempt = record.attempt

    @Volatile
    private var cancelledAtMs: Long? = null

    override fun milestones(afterSeq: Long) = replayMilestones(id, afterSeq)

    override fun deltas(): Flow<D> = deltas.read()

    override suspend fun await(): Outcome<O> = outcome.await()

    override suspend fun cancel() {
      if (cancelRequested.complete(Unit)) cancelledAtMs = clock.nowMs()
    }

    suspend fun awaitCompletion() {
      outcome.await()
    }

    suspend fun run() {
      val result = try {
        attempts()
      } catch (e: CancellationException) {
        throw e
      } catch (e: Exception) {
        Outcome.Failed(FailureCode.EXECUTION_FAILED, e.describe(), transient = false)
      }
      finish(result)
    }

    private suspend fun attempts(): Outcome<O> {
      val excluded = mutableSetOf<ModelKey>()
      var last: Outcome.Failed? = null
      var tries = 0
      while (tries < config.maxAttempts) {
        stopReason()?.let { return it }
        val provider = when (val found = findProvider(excluded)) {
          is Found.Ready -> found.provider
          // The first provider's failure explains more than "nothing is left to try".
          is Found.Ended -> return if (found.outcome is Outcome.Failed && last != null) last else found.outcome
        }
        move(JobState.READY, provider.reason)
        val permit = when (val waited = untilStopped { arbiter.acquire(slotRequest(provider, operation, record.options.callerId, record.options, startedAtMs)) }) {
          is Waited.Value -> waited.value
          is Waited.Stopped -> return waited.outcome
        }
        tries++
        attempt++
        when (val result = execute(provider, permit)) {
          is Outcome.Failed -> {
            last = result
            if (result.transient) delay(config.retryDelayMs * tries) else excluded += provider.key
            deltas.reset()
          }
          else -> return result
        }
      }
      return last ?: Outcome.Failed(FailureCode.EXECUTION_FAILED, "No attempt was made", transient = false)
    }

    private suspend fun findProvider(excluded: Set<ModelKey>): Found<O> {
      val options = record.options
      val query = RouteQuery(
        operation.id, session = false, effectiveScope, options.allowedLocations, options.modelPin, options.deadlineMs, excluded,
      )
      var route = resolver.resolve(query)
      route.providers.firstOrNull { it.plugin.location != ExecutionLocation.PAIRED_MAC }?.let { return Found.Ready(it) }
      val installable = provisioner
        ?.takeIf { ExecutionLocation.ON_DEVICE in options.allowedLocations }
        ?.installableFor(operation.id, options.modelPin)
      if (installable != null) {
        move(JobState.WAITING_INSTALL, "${installable.id} (${installable.downloadBytes} bytes)")
        when (val waited = untilStopped { runCatching { provisioner.ensureInstalled(installable.digest) } }) {
          is Waited.Stopped -> return Found.Ended(waited.outcome)
          is Waited.Value -> waited.value.exceptionOrNull()?.let { e ->
            // A missing download is reported as itself. It never justifies sending data elsewhere.
            return Found.Ended(Outcome.Failed(FailureCode.INSTALL_FAILED, e.describe(), transient = true))
          }
        }
        route = resolver.resolve(query)
      }
      route.providers.firstOrNull()?.let { return Found.Ready(it) }
      val code = if (options.modelPin != null) FailureCode.PIN_UNAVAILABLE else FailureCode.NO_PROVIDER
      val why = route.rejected.joinToString("; ").ifEmpty { "Nothing installed supports ${operation.id}" }
      return Found.Ended(Outcome.Failed(code, why, transient = false))
    }

    /** Runs one attempt. The permit is released only when native work is known to have stopped. */
    private suspend fun execute(provider: Provider, permit: SlotArbiter.Permit): Outcome<O> {
      val signal = CancelSignal()
      val access = JobArtifacts()
      val attemptLive = java.util.concurrent.atomic.AtomicBoolean(true)
      val grantedAt = clock.nowMs()
      var firstDeltaAt: Long? = null
      move(JobState.RESERVED, provider.key.pluginId)
      val work: Deferred<Attempt<O>> = scope.async {
        var lease: ResidencyManager.Lease? = null
        try {
          lease = loadChecked(provider, LoadConfig(contextTokens = contextTokens(provider)))
          if (signal.isCancelled) {
            return@async Attempt(PluginResult.Cancelled(CancelDisposition.STOPPED_CLEANLY), lease.model.actualBackend, lease)
          }
          if (attemptLive.get()) move(JobState.RUNNING, lease.model.actualBackend)
          val result = lease.model.execute(
            operation, input, access,
            { delta ->
              if (attemptLive.get()) {
                if (firstDeltaAt == null) firstDeltaAt = clock.nowMs()
                deltas.append(delta)
              }
            },
            signal,
          )
          Attempt(result, lease.model.actualBackend, lease)
        } catch (e: CancellationException) {
          throw e
        } catch (e: SmokeCheckFailed) {
          Attempt(PluginResult.Failed(FailureCode.LOAD_FAILED, e.describe(), transient = false), "", lease)
        } catch (e: OutOfMemoryError) {
          Attempt(PluginResult.Failed(FailureCode.OUT_OF_MEMORY, e.describe(), transient = true), "", lease)
        } catch (e: Exception) {
          val code = if (lease == null) FailureCode.LOAD_FAILED else FailureCode.EXECUTION_FAILED
          Attempt(PluginResult.Failed(code, e.describe(), transient = false), "", lease)
        } finally {
          withContext(NonCancellable) { lease?.release() }
        }
      }
      val stop = untilStopped { work.join() }
      if (stop is Waited.Stopped) {
        attemptLive.set(false)
        signal.cancel()
        val disposition = settle(provider, permit, work)
        access.discard()
        return if (stop.outcome is Outcome.Cancelled) Outcome.Cancelled(disposition) else stop.outcome
      }
      attemptLive.set(false)
      val done = work.await()
      val result = done.result
      if (result is PluginResult.Failed && result.code == FailureCode.WORKER_DIED) {
        residency.forgetPlugin(provider.plugin.pluginId)
      }
      permit.release()
      if (provider.plugin.requiresCalibration && result is PluginResult.Failed &&
        result.code in setOf(FailureCode.WORKER_DIED, FailureCode.LOAD_FAILED, FailureCode.EXECUTION_FAILED)) {
        profiles.recordUnusable(provider.key, result.message)
      }
      if (result is PluginResult.Failed && result.code == FailureCode.OUT_OF_MEMORY) residency.evictIdle()
      return when (result) {
        is PluginResult.Completed -> commit(provider, done, result, access, grantedAt, firstDeltaAt)
        is PluginResult.Failed -> {
          access.discard()
          Outcome.Failed(result.code, result.message, result.transient)
        }
        is PluginResult.Cancelled -> {
          access.discard()
          Outcome.Cancelled(result.disposition)
        }
      }
    }

    private suspend fun settle(provider: Provider, permit: SlotArbiter.Permit, work: Deferred<*>): CancelDisposition =
      settleStopped(work, provider.plugin, residency, permit, config.cancelGraceMs, scope)

    private suspend fun commit(
      provider: Provider,
      done: Attempt<O>,
      result: PluginResult.Completed<O>,
      access: JobArtifacts,
      grantedAt: Long,
      firstDeltaAt: Long?,
    ): Outcome<O> {
      val output = result.output
      val outputRefs = operation.outputRefs(output)
      val problem = operation.outputProblem(input, output)
        ?: outputRefs.firstOrNull { it !in access.written && it !in refs }?.let { "The output names an artifact this job did not write" }
      if (problem != null) {
        access.discard()
        return Outcome.Failed(FailureCode.INVALID_OUTPUT, problem, transient = false)
      }
      val now = clock.nowMs()
      val outputJson = Json.encodeToString(operation.outputSerializer, output)
      val coldLoad = done.lease?.coldLoadMs ?: 0
      val receipt = Receipt(
        jobId = id,
        operationId = operation.id,
        pluginId = provider.plugin.pluginId,
        bundleDigest = result.remote?.modelDigest ?: provider.bundle.digest,
        location = provider.plugin.location,
        requestedBackend = LoadConfig().requestedBackend,
        actualBackend = result.remote?.backend ?: done.backend,
        placementReason = provider.reason,
        attempt = attempt,
        inputDigests = refs.map { it.digest },
        outputDigest = Digest.of(outputJson),
        outputRefs = outputRefs,
        privacyScope = effectiveScope,
        warmStart = done.lease?.warm ?: false,
        queueWaitMs = grantedAt - startedAtMs,
        coldLoadMs = coldLoad,
        firstDeltaMs = firstDeltaAt?.minus(grantedAt),
        totalMs = now - grantedAt,
        completedAtMs = now,
        peerId = result.remote?.peerId,
      )
      outputRefs.forEach { artifacts.retain(it, outputOwner(id)) }
      access.discard()
      profiles.recordUsable(provider.key, done.backend)
      profiles.recordRun(provider.key, operation.id, receipt.totalMs - coldLoad, receipt.firstDeltaMs, memoryBytes())
      return Outcome.Success(output, receipt)
    }

    private suspend fun finish(result: Outcome<O>) = withContext(NonCancellable) {
      val stored = when (result) {
        is Outcome.Success -> StoredOutcome(
          outputJson = Json.encodeToString(operation.outputSerializer, result.value), receipt = result.receipt,
        )
        is Outcome.Failed -> StoredOutcome(failure = result.code, message = result.message, transient = result.transient)
        is Outcome.Cancelled -> StoredOutcome(disposition = result.disposition)
        Outcome.Expired -> StoredOutcome()
      }
      val state = when (result) {
        is Outcome.Success -> JobState.COMPLETED
        is Outcome.Failed -> JobState.FAILED
        is Outcome.Cancelled -> JobState.CANCELLED
        Outcome.Expired -> JobState.EXPIRED
      }
      val detail = when (result) {
        is Outcome.Failed -> "${result.code}: ${result.message}"
        is Outcome.Cancelled -> result.disposition.name
        else -> ""
      }
      // Committed under the admission lock, so a duplicate request sees the running job or its result.
      admission.withLock {
        val milestone = journal.transition(id, state, clock.nowMs(), attempt, detail, stored)
        running.remove(id)
        publish(milestone)
      }
      artifacts.release(inputOwner(id))
      val now = clock.nowMs()
      evidence.record(
        Evidence.JobEnded(
          id, operation.id, state, attempt,
          totalMs = now - startedAtMs,
          failure = (result as? Outcome.Failed)?.code,
          disposition = (result as? Outcome.Cancelled)?.disposition,
          cancelLatencyMs = cancelledAtMs?.takeIf { result is Outcome.Cancelled }?.let { now - it },
          receipt = (result as? Outcome.Success)?.receipt,
        ),
      )
      deltas.close()
      outcome.complete(result)
    }

    private suspend fun move(state: JobState, detail: String) =
      publish(journal.transition(id, state, clock.nowMs(), attempt, detail))

    private fun contextTokens(provider: Provider): Int {
      val wanted = (input as? ai.symbiotic.core.contracts.mesh.GenerateTextInput)?.contextTokens ?: LoadConfig().contextTokens
      return minOf(wanted, provider.bundle.manifest?.maxContextTokens ?: wanted)
    }

    private fun stopReason(): Outcome<O>? = when {
      cancelRequested.isCompleted -> Outcome.Cancelled(CancelDisposition.STOPPED_CLEANLY)
      record.options.deadlineMs?.let { it <= clock.nowMs() } == true -> Outcome.Expired
      else -> null
    }

    /** Runs [block] until it finishes, the caller cancels or the deadline passes. */
    @OptIn(ExperimentalCoroutinesApi::class)
    private suspend fun <T> untilStopped(block: suspend () -> T): Waited<T, O> {
      val task = scope.async { block() }
      val remaining = record.options.deadlineMs?.let { (it - clock.nowMs()).coerceAtLeast(0) }
      val stopped: Outcome<O>? = select {
        task.onJoin { null }
        cancelRequested.onJoin { Outcome.Cancelled(CancelDisposition.STOPPED_CLEANLY) }
        if (remaining != null) onTimeout(remaining) { Outcome.Expired }
      }
      if (stopped == null) return Waited.Value(task.await())
      task.cancel()
      // The wait may have been granted a slot at the same moment. Give it back.
      if (task.isCompleted || task.isCancelled) {
        task.invokeOnCompletion {
          @OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
          if (it == null) (task.getCompleted() as? SlotArbiter.Permit)?.release()
        }
      }
      return Waited.Stopped(stopped)
    }

    private inner class JobArtifacts : ArtifactAccess {
      private val owner = "attempt:${id.value}:${UUID.randomUUID()}"
      val written: MutableSet<ArtifactRef> = ConcurrentHashMap.newKeySet()

      override suspend fun open(ref: ArtifactRef): InputStream {
        require(ref in refs || ref in written) { "This job was not given artifact ${ref.digest.short}" }
        return artifacts.open(ref)
      }

      override suspend fun write(mimeType: String, source: InputStream): ArtifactRef =
        artifacts.putDerived(mimeType, refs, owner, source, atMost = record.options.inlineScope).also { written += it }

      suspend fun discard() = artifacts.release(owner)
    }
  }

  private inner class FinishedJob<D : Any, O : Any>(
    override val id: JobId,
    private val result: Outcome<O>,
  ) : JobHandle<D, O> {
    override fun milestones(afterSeq: Long) = replayMilestones(id, afterSeq)

    override fun deltas(): Flow<D> = kotlinx.coroutines.flow.emptyFlow()

    override suspend fun await() = result

    override suspend fun cancel() = Unit
  }

  private class Attempt<O : Any>(
    val result: PluginResult<O>,
    val backend: String,
    val lease: ResidencyManager.Lease?,
  )

  private sealed interface Found<out O : Any> {
    class Ready(val provider: Provider) : Found<Nothing>

    class Ended<O : Any>(val outcome: Outcome<O>) : Found<O>
  }

  private sealed interface Waited<out T, out O : Any> {
    class Value<T>(val value: T) : Waited<T, Nothing>

    class Stopped<O : Any>(val outcome: Outcome<O>) : Waited<Nothing, O>
  }

  private companion object {
    const val DRAIN_POLL_MS = 20L

    fun inputOwner(id: JobId) = "job-input:${id.value}"

    fun outputOwner(id: JobId) = "receipt:${id.value}"
  }
}

internal class SmokeCheckFailed(message: String) : Exception(message)

internal fun Throwable.describe(): String = message ?: this::class.simpleName ?: "Unknown error"

private fun <O : Any> StoredOutcome.toOutcome(operation: Operation<*, *, O>): Outcome<O>? {
  val json = outputJson ?: return null
  return Outcome.Success(Json.decodeFromString(operation.outputSerializer, json), receipt ?: return null)
}

/**
 * Waits for cancelled native work. The slot and memory stay accounted for until the work returns or
 * its worker process is confirmed dead.
 */
internal suspend fun settleStopped(
  work: kotlinx.coroutines.Job,
  plugin: RuntimePlugin,
  residency: ResidencyManager,
  permit: SlotArbiter.Permit,
  graceMs: Long,
  scope: CoroutineScope,
): CancelDisposition {
  if (withTimeoutOrNull(graceMs) { work.join() } != null) {
    permit.release()
    return CancelDisposition.STOPPED_CLEANLY
  }
  if (plugin is ReapablePlugin) {
    plugin.reap()
    residency.forgetPlugin(plugin.pluginId)
    work.cancel()
    permit.release()
  } else {
    scope.launch {
      work.join()
      permit.release()
    }
  }
  return CancelDisposition.UNACKNOWLEDGED_NEEDS_REAP
}
