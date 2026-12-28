# Android inference integration plan

Written 27 December 2026 · [Architecture](ARCHITECTURE.md) · [Device gate results](DEVICE_GATES.md)

First proof: install Symbiotic on the Pixel 11 Pro XL and Xiaomi 15T Pro (DIMENSITY). Let the installed app provision compatible small models. Disconnect the Mac and disable networking. Send a fresh request on engine A, switch to engine B, send a second request and switch back to engine A. Show the actual model digest, backend and output for each run. The phones must remain usable when the test client exits.

This is a design and test plan. None of the gates below is signed off by this document. The first implementation change is to remove the abandoned local composite build and its dependency and packaging overrides, then enforce a CI native-library audit (apkanalyzer and readelf -d) that fails the build on unisolated duplicate SONAMEs (libonnxruntime.so, libc++_shared.so, libomp.so). Preserve unrelated edits. Start from a checkout that builds without another application’s source tree.

## External components

The AI Mesh: unified Android inference substrate survey identified five Android projects worth evaluating. Links below identify the upstream revisions reviewed for this proposal. To avoid complexity collapse from stitching incompatible domain models together, Symbiotic owns core:contracts, core:spi and its host scheduler directly; upstream repositories are evaluated strictly as leaf adapters, isolated utilities or reference patterns.

| Upstream | Scoped reuse experiment | Reject or isolate when |
| --- | --- | --- |
| PolyEngineInfer | Adapt the LiteRT-LM and llama.cpp wrappers behind Symbiotic’s RuntimePlugin SPI first. Test ONNX GenAI once SONAME isolation is verified; evaluate ExecuTorch only when a target model requires it. | Native execution outlives cancellation without reporting UNACKNOWLEDGED_NEEDS_REAP, sessions share mutable KV or decoder state, or tokens drop under load. |
| OnDeviceAi | Reuse or adapt HTTP range-download, ETag/validator check and WorkManager progress helpers inside ManagedBundleInstaller. | Resume appends bytes after an upstream revision change or any fallback path returns canned example text. Only verified engines may emit outputs. |
| TinyAI | Reuse compatible pagination and Hugging Face metadata parsing for optional catalog discovery feeding candidate inspection. | A file extension or model card alone marks a bundle runnable. Require a complete manifest, verified digests and a passing device probe. |
| Harnex | Reference its memory-trim, warm-residency and Binder client-death handling patterns while building Symbiotic’s host. Do not import a full text-centric host queue beneath Symbiotic. | Importing code drags in a second job scheduler, ties scheduling to a single text decoder or couples core contracts to an upstream app module. |
| EdgeDroid SDK | Reference its opaque handle isolation at the JNI boundary if helpful for LoadedModel wrappers. Do not import its plugin registry. | Any imported routing helper bypasses Symbiotic’s single capability, privacy and hardware resolver. |

**Selection and native packaging rule.** Do not layer an upstream scheduler, provider registry or download coordinator beneath Symbiotic’s own equivalents. Prefer released Maven artifacts with stable ABIs where they fit RuntimePlugin cleanly; any copied source adaptation requires a local owner, minimal surface area and a recorded upstream revision and license notice.

The earlier local build packaged two incompatible ONNX Runtime binaries under libonnxruntime.so. packagingOptions.pickFirst is prohibited for conflicting native engines. Either verify a single shared native binary across all in-process consumers on arm64-v8a, or run conflicting native plugins inside Symbiotic’s internal android:process=":inference" worker process behind ParcelFileDescriptor and ArtifactRef transport.

## Model acquisition and runtime support

Separate inventory reporting from bundle installation:

1. Every asset provider implements a read-only InventorySource reporting verified model descriptors, capabilities, digests or SDK asset versions and local disk footprint. This puts ManagedBundleInstaller, SDK-managed Xybrid assets and Android system providers in one unified inventory without forcing SDK-internal files through Symbiotic’s HTTP downloader.
2. ManagedBundleInstaller owns an app-curated catalog of reviewed manifests. Discovery results remain untrusted candidates until every required file role, license/redistribution term, runtime constraint and SHA-256 digest is pinned. No private object store or pre-existing laptop cache is assumed.

| Target | Initial candidate | What must be demonstrated |
| --- | --- | --- |
| Primary local text (Engine A) | Qwen3 0.6B with LiteRT-LM | Pin a compatible conversion, cold-load it and decode unseen prompts offline on both phones. |
| Independent local text (Engine B) | Small GGUF quantization (Qwen2.5 or Qwen3 0.5B–0.6B) through llama.cpp for Android | Independent C/C++ runtime with no libonnxruntime.so conflict against Xybrid. Verify chat template, tokenizer, memory footprint and Gate 3/4 A → B → A switching against LiteRT-LM. |
| Conditional third text engine | Qwen2.5 0.5B Instruct with ONNX Runtime Mobile / GenAI | Qualify only after verifying ABI coexistence with Xybrid’s ONNX binary or running inside the :inference worker process. Confirm graph operators, KV cache loop and tokenizer. |
| Speech and vision | Existing Xybrid speech adapter, Android system providers where available, task-specific LiteRT or ONNX graphs | Route loads, slot leases and unloads through the host. Surface SDK-managed assets via InventorySource to prevent duplicate downloads. |

Expose a bundle-inspection call that diagnoses incompatibility explicitly (unsupported operator, mismatched tokenizer, raw training checkpoint, missing companion file or unsupported SoC delegate). The plan does not promise arbitrary weights can run on arbitrary phones.

**First launch.** Detect ABI, Android version, SoC, free storage, total RAM and accelerator delegates. Select a reviewed small starter bundle and report planned byte counts through the test client. Begin download automatically when network policy and free space (staging plus final size) permit. Persist progress, retry state and failure causes across restarts using Android background work owned by ManagedBundleInstaller. Defer large optional packs.

**Install.** Resolve a versioned manifest listing model family, supported operations, file roles, SHA-256 digests, byte sizes, tokenizer/processor config, context bounds, quantization/dtype and compatible plugin versions. Coalesce concurrent requests by digest. Stage downloads privately, verify ETag / If-Range validators on resume and restart cleanly if the remote file changed or the server ignores byte ranges. Verify all file digests before atomic directory rename into active inventory. Route user-selected local file imports through identical manifest and digest checks.

**Swap.** Register RuntimePlugin implementations at build time; discover verified bundles as data. Before activating a new default bundle, load it in an isolated probe session and pass a deterministic smoke check, then flip the default binding atomically. Pin each admitted attempt to its resolved bundle digest. Drain active leases before unloading weights or deleting superseded files. Where memory allows only one heavy model resident, drain active leases first, unload, load the target and roll back to the previous verified binding on smoke-check failure. An explicit ModelPin fails visibly when unavailable rather than silently substituting another model.

## Typed execution

Consumers interact exclusively through core:contracts using content-addressed ArtifactRef handles and typed operations. Incremental streaming payloads carry their own compile-time delta type D and stream over an ephemeral hot Flow, keeping token and media streaming separate from durable SQLite lifecycle milestones.



```kotlin
@JvmInline value class Digest(val sha256Hex: String)
@JvmInline value class ArtifactId(val value: String)
enum class PrivacyScope {
    DEVICE_ONLY,          // Default; automatically inherited by all derived artifacts
    PAIRED_PEER_ALLOWED   // Eligible for authenticated paired-Mac stage offload when permitted
}
data class ArtifactRef(
    val id: ArtifactId,
    val digest: Digest,
    val mimeType: String,
    val byteSize: Long,
    val privacyScope: PrivacyScope
)
enum class SlotClass { HEAVY_COMPUTE, LIGHT_STREAM, METADATA_ONLY }
interface Operation<I : Any, D : Any, O : Any> {
    val id: String
    val slotClass: SlotClass
    fun inputRefs(input: I): List<ArtifactRef> = emptyList()
}
interface MeshClient {
    suspend fun <I : Any, D : Any, O : Any> submit(
        operation: Operation<I, D, O>,
        input: I,
        options: RequestOptions
    ): Admission<D, O>
    suspend fun <Cfg : Any, InPkt : Any, OutPkt : Any> openSession(
        spec: LiveSessionSpec<Cfg, InPkt, OutPkt>,
        config: Cfg,
        options: SessionOptions
    ): SessionAdmission<InPkt, OutPkt>
}
interface JobHandle<out D : Any, out O : Any> {
    val id: JobId
    /** Durable lifecycle transitions (Accepted -> Ready -> Reserved -> Running -> Terminal) replayed from SQLite. */
    fun milestones(afterSeq: Long = 0L): Flow<JobMilestone>
    /** Ephemeral live stream of tokens, partial hypotheses or preview refs; not persisted per packet. */
    fun deltas(): Flow<D>
    suspend fun await(): Outcome<O>
    suspend fun cancel()
}
interface RuntimePlugin {
    val pluginId: String
    val supportedOperations: Set<String>
    suspend fun probe(bundle: VerifiedBundle, level: ProbeLevel): ProbeVerdict
    suspend fun load(bundle: VerifiedBundle, config: LoadConfig): LoadedModel
}
interface LoadedModel {
    val bundleDigest: Digest
    val actualBackend: String
    val estimatedFootprintBytes: Long
    suspend fun <I : Any, D : Any, O : Any> execute(
        operation: Operation<I, D, O>,
        input: I,
        emitDelta: suspend (D) -> Unit,
        cancelSignal: CancelSignal
    ): PluginResult<O>
    suspend fun unload()
}
enum class CancelDisposition {
    STOPPED_CLEANLY,
    UNACKNOWLEDGED_NEEDS_REAP
}
```



| Operation | Input (I) | Incremental delta (D) | Final result (O) |
| --- | --- | --- | --- |
| Generate text | Prompt, context bound, optional JSON/structured schema | Ordered text tokens | Validated text or structured payload + ArtifactRef (domain-agnostic; editor EditProposal wrapping stays in app domain) |
| Transcribe | Audio ArtifactRef, format, language hint | Partial transcript hypotheses | Timestamped transcript ArtifactRef and segments |
| Synthesize | Text, voice ID and sampling parameters | PCM audio chunks | Audio ArtifactRef and duration |
| Detect scenes | Video/frame ArtifactRef batch and timestamps | Bounded frame observations | Scene intervals and metadata ArtifactRef |
| Animate portrait | Portrait ArtifactRef, audio ArtifactRef and timing | Progress or preview frame refs | Video ArtifactRef and A/V sync report |

## Durable queue, live sessions and recovery

1. **Idempotent job admission (submit).** Every job carries (callerId, idempotencyKey), operation ID, input digests, effective PrivacyScope, deadline, priority, persistence class, allowed execution locations, optional ModelPin and optional WorkflowHint(groupId, workflowDeadlineMs, remainingStages). Matching (callerId, idempotencyKey, payloadDigest) attaches to the existing job; key reuse with mismatched payload fails immediately.
2. **Backpressure without premature memory holds.** Bound pending jobs by count and ArtifactStore staging bytes per caller and globally. Reject oversized inputs or return a typed overload response while preserving control capacity for cancellation and completion. Queued jobs hold zero native model or accelerator reservations.
3. **Lightweight milestone journaling.** Persist durable job state transitions (accepted → waiting_install → ready → reserved → running → terminal) and committed output ArtifactRef receipts in SQLite. Keep incremental deltas() in bounded memory buffers so 40+ token/s decoding or audio synthesis does not thrash flash storage. On process restart, reconcile interrupted running attempts before bounded retry and do not re-execute already committed jobs.
4. **Lease-governed live sessions (openSession).** Real-time conversations, camera transforms and live avatars acquire a host slot and residency lease through openSession rather than polling the batch journal. Each session port defines bounded buffer capacity, clock alignment and explicit drop policy (for example, drop-oldest preview frame with telemetry counters vs. ordered audio/token streams with explicit barge-in reset). Closing or losing the last session owner stops native streaming and writes one summary Receipt.
5. **Honest cancellation.** cancel() signals native stop. The host retains the job’s slot permit and model memory accounting until the plugin returns STOPPED_CLEANLY or the :inference worker process is reaped after a bounded grace timeout (UNACKNOWLEDGED_NEEDS_REAP). Late emissions from retired attempts are discarded.

## Resumable workflows without a host DAG engine

Multi-stage pipelines do not require a custom graph DSL, cycle validator or intermediate buffer manager inside the inference host. Instead, SymbioticOrchestrator composes stages using standard Kotlin structured concurrency (coroutineScope and async), ArtifactStore references and deterministic per-stage idempotency keys.

```mermaid
flowchart LR
    Clip[Clip ArtifactRef] -->|Media3 demux| Audio[Audio ArtifactRef]
    Clip -->|Media3 extract| Frames[Frames ArtifactRef]
    Audio -->|MeshClient.submit| Transcript[Transcript ArtifactRef]
    Frames -->|MeshClient.submit| Scenes[Scenes ArtifactRef]
    Transcript --> Context[Orchestrator context]
    Scenes --> Context
    Context -->|MeshClient.submit| StructuredOut[Validated JSON + Receipt]
    StructuredOut -->|ProposalBridge| Proposal[EditProposal -> ProjectStore]
```



1. **Crash-resumable replay.** Computing each stage’s idempotencyKey from hash(workflowId, stageName, inputDigests) means re-invoking the suspend function after process death immediately recovers already-committed stages (such as Transcript) from the host journal with zero duplicate inference, then executes remaining stages.
2. **Structural privacy propagation.** Whenever ArtifactStore records an output derived from input ArtifactRef handles, the output inherits DEVICE_ONLY if any ancestor was DEVICE_ONLY. Downstream stages cannot accidentally leak private local transcripts or frames to a remote peer.
3. **Reference-counted cleanup.** ArtifactStore retains stage outputs while referenced by an active workflow, pending EditProposal or durable receipt window, then reclaims unreferenced blobs cleanly on failure or cancellation.
4. **Live stream synchronization.** For multi-port live sessions (openSession), enforce per-port timestamps, bounded jitter windows and explicit barge-in Epoch IDs so stale tokens or PCM frames from an interrupted turn cannot bleed into the next turn. See MediaPipe synchronization and AgentFlow graph design as structural references.

## Scheduling and resource arbitration

Android unified memory (UMA) and vendor NPU/GPU drivers (mmap pages, DMA-BUF heaps) rarely expose exact per-pool byte accounting to user space. Avoid brittle analytical multi-pool byte formulas in favor of coarse slot permits, a single LRU residency manager and empirically verified co-residency pairs. Start with 1 × HEAVY_COMPUTE slot active at a time to establish a repeatable baseline.

1. **Filter.** Check PrivacyScope, allowedLocations, operation support, verified bundle state, passing device probe, ModelPin, deadline feasibility and device storage/memory health on every initial route, retry, fallback or peer offload.
2. **Rank.** Score eligible providers using measured cold-load cost, warm residency state, queue wait, WorkflowHint deadline slack and per-caller fairness aging so background jobs progress without starving interactive turns.
3. **Reserve.** Atomically acquire the operation’s SlotClass permit (HEAVY_COMPUTE or LIGHT_STREAM) together with a lease on the LoadedModel inside the LRU residency manager. Evict idle unleased models before loading a new heavy bundle. Allow two models (for example, a streaming speech model and a small text LLM) to hold concurrent residency and permits only when (deviceModel, pluginA, digestA, pluginB, digestB) appears in the measured co-residency allowlist.
4. **Adapt.** On Android onTrimMemory callbacks or elevated PowerManager thermal status, evict unleased cached weights immediately, clamp concurrency back to 1 × HEAVY_COMPUTE slot and require sustained recovery before re-enabling co-residency. Adjust context bounds only within the caller’s explicitly permitted range; otherwise defer or fail cleanly.
5. **Measure.** Persist per-device profiles (build fingerprint, driver/delegate, bundle digest, cold load ms, prefill/decode rates, peak PSS + native heap, thermal delta) to drive ranking and co-residency qualification.

Use Band, Triton’s rate limiter and MLC as scheduling references while keeping Symbiotic’s Android host as the sole admission authority.

## Eight integrations by architectural role

Group the eight integrations by their exact boundary role so consumer storage features do not leak into the inference host, and keep provider identity explicit in every Receipt. Passing a local substitute certifies the local capability under its own plugin ID; it does not certify an absent external endpoint.

| Integration | Architectural role and phone path | Evidence required |
| --- | --- | --- |
| Xybrid | In-process provider plugin (RuntimePlugin). Exposes SDK-managed speech assets via InventorySource; routes load, execution and unload leases through the host. | Cold-load and run ASR and TTS, release unleased memory and reopen offline in the installed APK without SONAME conflicts. |
| Voicebox | Optional remote provider plugin. Falls back to a qualified local TTS/ASR plugin when unreachable or disallowed by DEVICE_ONLY. | Synthesize an unseen sentence, play or loop back and transcribe distinctive words locally; certify the Voicebox endpoint separately when online. |
| ComfyUI | Optional remote template provider. Invert integration: map explicitly supported Symbiotic image/video operations onto pinned ComfyUI workflow templates rather than parsing arbitrary ComfyUI JSON graphs into local tasks. | A fresh prompt and seed yield a validated media ArtifactRef and receipt; unsupported template parameters fail fast before submission. |
| LocAvatar | Provider plugin + live session endpoint. Supports offline talking-head submit jobs and openSession avatar rendering when weights pass device probe. | Drive a fresh portrait with synthesized voice, inspect motion continuity and measure A/V lip-sync offset separately from protocol handshake. |
| StreamingSwap | Live frame transform plugin (openSession). Enabled only when a verified local or explicitly permitted peer engine and weights exist. | Measure actual frame transformation, temporal continuity, dropped-frame counters and end-to-end latency. Relay, echo or bare socket open fails. |
| Sophon Realtime | Composite live turn pipeline (openSession). Coordinates streaming ASR → text generation → streaming TTS under one turn epoch and shared residency lease. | Interrupt playback mid-turn (barge-in). Measure stop latency and confirm zero stale tokens or PCM buffers leak into the following turn. |
| Open Notebook | Domain consumer of MeshClient. Owns its own local SQLite/FTS notebook storage, chunking and citation spans in an app/feature module; submits embedding and generation jobs to MeshClient. | Ingest a unique document, restart offline, query a specific fact and return the grounded answer with matching source character spans. |
| AIRI | Domain consumer of MeshClient. Owns explicit multi-session conversation history; consumes MeshClient generation and speech operations. | Reference an earlier turn, cancel an in-flight response and verify zero context bleed across two concurrent AIRI sessions. |

No service is presumed to be running on the laptop. Report unreachable external endpoints as unavailable and record local provider passes under their actual plugin IDs.

## When the phone may use the Mac

Execution defaults to ON_DEVICE and ArtifactRef privacy defaults to DEVICE_ONLY. Model manifest and weight downloads obey their own network policy and grant zero authority to transmit user prompts or media. The paired 128 GB Mac acts as an optional peer provider for a single stage only when all three conditions hold:

1. RequestOptions.allowedLocations explicitly includes PAIRED_MAC.
2. Every input ArtifactRef to that stage carries PrivacyScope.PAIRED_PEER_ALLOWED (meaning no DEVICE_ONLY ancestor taints the input).
3. Measured local hardware, memory or missing runtime support prevents local execution within deadline.

Before transmitting, log the unmet local constraint, authenticated peer identity, operation ID, input digests and output contract. Transfer only the stage’s scoped ArtifactRef streams over an authenticated, encrypted peer channel. Verify the returned payload digest, remote model digest and attempt ID before committing one Receipt. Propagate cancel() across the peer channel. A peer timeout, disconnect or pairing failure fails or retries locally within policy; it does not authorize public cloud fallback.

## Seven implementation gates

Run each gate on both physical devices (Pixel 11 Pro XL and Xiaomi 15T Pro) using the installed user APK, test-owned media and a separate instrumented test client. Do not pre-seed private app storage, return canned outputs or count an emulator as a device pass. Record each phone independently as passed, failed, blocked or untested.

| Gate | Deliverable | Required device proof |
| --- | --- | --- |
| 1. Establish the sole execution owner | Clean standalone build, CI native SONAME collision check, Symbiotic-owned core:contracts + core:spi and one bounded host scheduler (submit + openSession lease arbiter). Remove direct adapter bypasses on migrated paths. | Trace a fresh request from client to host. Saturate pending limits to observe typed overload, responsive cancellation with CancelDisposition and idempotent deduplication on retry. Confirm zero duplicate unisolated .so clashes in the packaged APK. |
| 2. Provision on startup | Unified InventorySource, ManagedBundleInstaller, free-space checks, WorkManager resume and atomic digest verification. | Cold-start with empty storage. Interrupt a download, kill and relaunch the app, and verify completed SHA-256 activation. Test corrupt partial bytes, insufficient disk space and a mutated remote file; confirm broken bundles stay unroutable. |
| 3. Run offline | Qualify LiteRT-LM (Qwen3 0.6B) and llama.cpp (GGUF) offline text plugins; qualify ONNX Runtime text if SONAME coexistence or :inference worker isolation is enabled. | Disable networking and disconnect the Mac. Cold-start each engine with distinct unseen prompts. Verify input-dependent answers, Receipt digests, plugin IDs and actual hardware backends on both phones. |
| 4. Switch models cleanly | Per-request ModelPin, LRU residency manager, isolated per-call KV state, lease draining, :inference worker reaping (if used) and corrupt-update rollback. | Execute A → B → A (LiteRT-LM ↔ llama.cpp) in one app session without restart. Trigger a default swap while an active request drains, cancel a concurrent request, verify an unavailable ModelPin fails explicitly and confirm zero cross-session prompt bleed. |
| 5. Execute a resumable media workflow | Coroutine workflow over ArtifactRef handles, deterministic stage idempotency keys, ProposalBridge → EditProposal revision checks and Media3 render parity. | Run clip → parallel ASR + scene detection → structured beat proposal. Kill the process after ASR finishes, relaunch with the same workflowId and verify ASR recovers from its journaled Receipt without re-inference. Verify divergent user edit conflict preservation plus preview/export parity. |
| 6. Qualify role-tiered integrations and pressure | Run the eight integrations by role (Providers, openSession pipelines, Domain consumers) alongside concurrent interactive + background media load. | Report local plugins and named external endpoints separately. Exercise barge-in cancellation on Sophon, thermal/memory trim adaptation (onTrimMemory), process death recovery and explicit reporting of any blocked external integration. |
| 7. Prove privacy-scoped Mac offload | Authenticated peer stage transport gated by ArtifactRef.privacyScope and allowedLocations. | Re-verify the offline local baseline with the Mac powered off or disconnected. Prove a job with a DEVICE_ONLY ancestor rejects PAIRED_MAC even if pinned. Permit one oversized PAIRED_PEER_ALLOWED stage, interrupt the link mid-run and verify clean recovery and single-commit provenance. |

## Evidence to keep

For every gate run, archive build commit, APK native-library manifest, device model and OS fingerprint, plugin and bundle digests, requested vs. actual backend, placement reason, queue wait, cold load time, time-to-first-token or frame, end-to-end latency, peak PSS/native memory, thermal status transitions, cancellation latency (CancelDisposition) and validation result. Store input and output SHA-256 digests with test-owned fixtures while excluding private user prompts, credentials and personal media from routine logs.

Benchmark identical fixtures across three progressive scheduler modes: (1) single active HEAVY_COMPUTE slot FIFO, (2) deadline-slack priority with caller aging and warm-model affinity, and (3) empirically allowlisted co-residency (for example, LIGHT_STREAM speech alongside HEAVY_COMPUTE text). Separate cold-load and warm-resident distributions, reporting sample counts, p50/p95 latencies, missed deadlines, dropped-frame counters, output quality checks and post-drain memory retention. Ship the simplest policy that satisfies the measured device workload; any optimization that degrades output validity or weakens privacy-scope or lease invariants fails review.

## Where the code differs from this plan

- **`execute` takes one more argument.** `LoadedModel.execute` also receives an `ArtifactAccess`, so that a plugin can read its inputs and store its outputs without seeing file paths or choosing a privacy scope.
- **There is a third execution location.** `CONFIGURED_SERVICE` covers endpoints that the user typed in, such as Voicebox. They need the same privacy permission as the Mac, but they are not the paired Mac.
- **A failed job can run again under its key.** Submitting the same key and payload after a failure, cancellation or expiry reopens the same job and keeps its history. A finished job is never run again.
- **LiteRT-LM reads its weights by path.** Its worker process belongs to the same application, so it can open the installed file. A file descriptor would add nothing. Prompts and results cross the process boundary as messages.
- **LiteRT-LM uses the CPU only.** The GPU package brings a second copy of the LiteRT classes. Adding it means solving that first and then measuring each phone.
- **Nothing was copied from the five upstream projects.** The released LiteRT-LM package and a pinned llama.cpp source release cover both engines, and the installer is small.
- **There is no third text engine.** ONNX GenAI needs its own ONNX Runtime, which would collide with the one inside Xybrid. The plan makes this engine conditional.
- **llama.cpp hides its symbols.** Xybrid ships its own `libllama.so`. Ours is linked statically into `libsymbiotic_llama.so`, which exports only its JNI functions, so the two cannot meet.
- **LocAvatar and StreamingSwap report why they are blocked.** LocAvatar sends video over WebRTC, which the application does not include. StreamingSwap has published neither its server nor its model. Both are registered with the host, and requests fail with that reason.
- **The AIRI server stays a chat connection.** Conversations use the companion module, which owns separate histories and runs on the host. The link to a running AIRI server only exchanges messages, so the host has nothing to schedule for it.
- **Qwen3 0.6B uses 8-bit weights.** The smaller 4-bit file named the wrong capital of France in the smoke check. It needs about 2.7 GB of memory. Phones with less than 7 GB are not offered it, and every phone starts with Qwen2.5 on llama.cpp.
- **ComfyUI has two templates.** One makes images from a Stable Diffusion checkpoint, and one makes short videos with Wan 2.1. Both use only nodes that ship with ComfyUI. The tests use a stand-in server.
- **Scene detection sees brightness only.** Frames are stored small and grey. A vision model compares them, and a plain comparison of brightness takes over when that model is not installed.
