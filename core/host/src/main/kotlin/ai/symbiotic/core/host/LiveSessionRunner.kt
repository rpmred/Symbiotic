package ai.symbiotic.core.host

import ai.symbiotic.core.contracts.mesh.ArtifactRef
import ai.symbiotic.core.contracts.mesh.ArtifactStore
import ai.symbiotic.core.contracts.mesh.DropPolicy
import ai.symbiotic.core.contracts.mesh.ExecutionLocation
import ai.symbiotic.core.contracts.mesh.JobPriority
import ai.symbiotic.core.contracts.mesh.LiveSession
import ai.symbiotic.core.contracts.mesh.LiveSessionSpec
import ai.symbiotic.core.contracts.mesh.OverloadScope
import ai.symbiotic.core.contracts.mesh.Packet
import ai.symbiotic.core.contracts.mesh.PortSpec
import ai.symbiotic.core.contracts.mesh.PrivacyScope
import ai.symbiotic.core.contracts.mesh.RejectionCode
import ai.symbiotic.core.contracts.mesh.SessionAdmission
import ai.symbiotic.core.contracts.mesh.SessionOptions
import ai.symbiotic.core.contracts.mesh.SessionReceipt
import ai.symbiotic.core.contracts.mesh.SessionTelemetry
import ai.symbiotic.core.spi.ArtifactAccess
import ai.symbiotic.core.spi.CancelSignal
import ai.symbiotic.core.spi.LiveModel
import ai.symbiotic.core.spi.LoadConfig
import java.io.InputStream
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.channels.ClosedSendChannelException
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.receiveAsFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

/** Runs live sessions on slots from the same arbiter as jobs. Packets never touch the journal. */
internal class LiveSessionRunner(
  private val scope: CoroutineScope,
  private val artifacts: ArtifactStore,
  private val resolver: ProviderResolver,
  private val arbiter: SlotArbiter,
  private val residency: ResidencyManager,
  private val profiles: DeviceProfiles,
  private val config: HostConfig,
  private val clock: MeshClock,
  private val evidence: EvidenceSink,
) {
  private val open = ConcurrentHashMap<String, Session<*, *, *>>()
  private val reserved = java.util.concurrent.atomic.AtomicInteger()

  suspend fun <Cfg : Any, I : Any, O : Any> open(
    spec: LiveSessionSpec<Cfg, I, O>,
    cfg: Cfg,
    options: SessionOptions,
  ): SessionAdmission<I, O> {
    val refs = spec.configRefs(cfg)
    if (refs.any { artifacts.verify(it) == null }) {
      return SessionAdmission.Rejected(RejectionCode.UNKNOWN_ARTIFACT, "An artifact is unknown or was altered")
    }
    val privacy = PrivacyScope.strictest(refs.map { it.privacyScope } + options.inlineScope)
    val route = resolver.resolve(
      RouteQuery(spec.id, session = true, privacy, options.allowedLocations, options.modelPin, deadlineMs = null),
    )
    val provider = route.providers.firstOrNull() ?: return SessionAdmission.Rejected(
      RejectionCode.UNSUPPORTED_OPERATION, route.rejected.joinToString("; ").ifEmpty { "Nothing supports ${spec.id}" },
    )
    if (reserved.incrementAndGet() > config.maxSessions) {
      reserved.decrementAndGet()
      return SessionAdmission.Overloaded(OverloadScope.SESSIONS, config.maxSessions.toLong())
    }
    var permit: SlotArbiter.Permit? = null
    var lease: ResidencyManager.Lease? = null
    var started = false
    try {
      val request = SlotRequest(
        key = provider.key,
        slotClass = spec.slotClass,
        local = provider.plugin.location == ExecutionLocation.ON_DEVICE,
        hasWeights = provider.bundle.footprintBytes > 0,
        callerId = options.callerId,
        priority = JobPriority.INTERACTIVE,
        deadlineMs = clock.nowMs() + options.admissionTimeoutMs,
        expectedMs = 0,
        enqueuedAtMs = clock.nowMs(),
      )
      permit = withTimeoutOrNull(options.admissionTimeoutMs) { arbiter.acquire(request) }
        ?: return SessionAdmission.Overloaded(OverloadScope.SESSIONS, 1)
      lease = residency.acquire(provider.plugin, provider.bundle, LoadConfig())
      val model = lease.model as? LiveModel ?: return SessionAdmission.Rejected(
        RejectionCode.UNSUPPORTED_OPERATION, "${provider.key.pluginId} cannot stream",
      )
      val session = Session(spec, cfg, refs, privacy, provider, model, permit, lease)
      open[session.id] = session
      session.start()
      started = true
      options.owner?.invokeOnCompletion { scope.launch { session.end("the owner ended") } }
      return SessionAdmission.Opened(session)
    } catch (e: CancellationException) {
      throw e
    } catch (e: Exception) {
      return SessionAdmission.Rejected(RejectionCode.UNSUPPORTED_OPERATION, "Could not start: ${e.describe()}")
    } finally {
      if (!started) {
        withContext(NonCancellable) { lease?.release() }
        permit?.release()
        reserved.decrementAndGet()
      }
    }
  }

  suspend fun closeAll() = open.values.toList().forEach { it.end("the host stopped") }

  private inner class Session<Cfg : Any, I : Any, O : Any>(
    private val spec: LiveSessionSpec<Cfg, I, O>,
    private val cfg: Cfg,
    private val refs: List<ArtifactRef>,
    private val privacy: PrivacyScope,
    private val provider: Provider,
    private val model: LiveModel,
    private val permit: SlotArbiter.Permit,
    private val lease: ResidencyManager.Lease,
  ) : LiveSession<I, O> {
    override val id: String = UUID.randomUUID().toString()
    private val startedAt = clock.nowMs()
    private val epoch = AtomicLong(1)
    private val received = AtomicLong()
    private val emitted = AtomicLong()
    private val droppedInput = AtomicLong()
    private val droppedOutput = AtomicLong()
    private val late = AtomicLong()
    private val stale = AtomicLong()
    private val newestInputUs = AtomicLong(Long.MIN_VALUE)
    private val interruptedAt = AtomicLong(-1)
    private val stopLatency = AtomicLong(-1)
    private val ending = AtomicBoolean(false)
    private val receipt = CompletableDeferred<SessionReceipt>()
    private val signal = CancelSignal()
    private val inbox = port<I>(spec.input, droppedInput)
    private val outbox = port<O>(spec.output, droppedOutput)
    private lateinit var work: Job

    override val telemetry: SessionTelemetry
      get() = SessionTelemetry(
        epoch = epoch.get(),
        received = received.get(),
        emitted = emitted.get(),
        droppedInput = droppedInput.get(),
        droppedOutput = droppedOutput.get(),
        lateInput = late.get(),
        staleOutput = stale.get(),
        lastStopLatencyMs = stopLatency.get().takeIf { it >= 0 },
      )

    override val output: Flow<Packet<O>> = flow {
      for (packet in outbox) {
        if (packet.epoch == epoch.get()) emit(packet) else stale.incrementAndGet()
      }
    }

    fun start() {
      work = scope.launch {
        val reason = try {
          model.stream(spec, cfg, inbox.receiveAsFlow(), epoch::get, SessionArtifacts(), ::deliver, signal)
          "the provider finished"
        } catch (e: CancellationException) {
          "stopped"
        } catch (e: Exception) {
          "failed: ${e.describe()}"
        } finally {
          // Before the slot is freed, and only once native work has returned.
          lease.release()
        }
        // end() waits for this job, so it runs outside it.
        scope.launch { end(reason) }
      }
    }

    private suspend fun deliver(packet: Packet<O>) {
      if (packet.epoch != epoch.get()) {
        stale.incrementAndGet()
        interruptedAt.get().takeIf { it >= 0 }?.let { stopLatency.set(clock.nowMs() - it) }
        return
      }
      try {
        outbox.send(packet)
        emitted.incrementAndGet()
      } catch (_: ClosedSendChannelException) {
        // The session ended while the provider was still emitting.
      }
    }

    override suspend fun send(packet: I, timestampUs: Long): Boolean {
      if (ending.get()) return false
      val newest = newestInputUs.accumulateAndGet(timestampUs, ::maxOf)
      val window = spec.input.jitterWindowUs
      if (window != null && newest - timestampUs > window) {
        late.incrementAndGet()
        return false
      }
      return try {
        inbox.send(Packet(epoch.get(), timestampUs, packet))
        received.incrementAndGet()
        true
      } catch (_: ClosedSendChannelException) {
        false
      }
    }

    override suspend fun interrupt(): Long {
      interruptedAt.set(clock.nowMs())
      stopLatency.set(0)
      return epoch.incrementAndGet()
    }

    override suspend fun close(): SessionReceipt {
      end("closed by the caller")
      return receipt.await()
    }

    override suspend fun awaitEnd(): SessionReceipt = receipt.await()

    suspend fun end(reason: String) {
      if (!ending.compareAndSet(false, true)) return
      withContext(NonCancellable) {
        inbox.close()
        signal.cancel()
        // A full output port must not keep the provider from noticing that it should stop.
        outbox.close()
        settleStopped(work, provider.plugin, residency, permit, config.cancelGraceMs, scope)
        artifacts.release("session:$id")
        open.remove(id)
        reserved.decrementAndGet()
        if (!reason.startsWith("failed")) profiles.recordUsable(provider.key, model.actualBackend)
        val done = SessionReceipt(
          id, spec.id, provider.plugin.pluginId, provider.bundle.digest, model.actualBackend,
          provider.plugin.location, clock.nowMs() - startedAt, telemetry, reason,
        )
        // An error message can quote what was said, so the evidence keeps only that it failed.
        evidence.record(Evidence.SessionEnded(done.copy(endReason = reason.substringBefore(':'))))
        receipt.complete(done)
      }
    }

    private inner class SessionArtifacts : ArtifactAccess {
      override suspend fun open(ref: ArtifactRef): InputStream {
        require(ref in refs) { "This session was not given artifact ${ref.digest.short}" }
        return artifacts.open(ref)
      }

      override suspend fun write(mimeType: String, source: InputStream): ArtifactRef =
        artifacts.putDerived(mimeType, refs, "session:$id", source, atMost = privacy)
    }
  }

  private fun <T : Any> port(spec: PortSpec, dropped: AtomicLong): Channel<Packet<T>> = when (spec.dropPolicy) {
    DropPolicy.NEVER -> Channel(spec.capacity)
    DropPolicy.DROP_OLDEST -> Channel(spec.capacity, BufferOverflow.DROP_OLDEST) { dropped.incrementAndGet() }
  }
}
