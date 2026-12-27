Edit with the Docs app
Make tweaks, leave comments, and share with others to edit at the same time.
NO THANKSUSE THE APP
please re-write the two documents i sent improvin...

Below are drop-in rewrites of docs/ARCHITECTURE.md and docs/ANDROID_INFERENCE_INTEGRATION.md. Both preserve your acceptance criteria, physical-device gates, and repository links while owning a thin core contract in Symbiotic, splitting durable jobs (submit) from live streams (openSession) under one resource arbiter, replacing the in-host DAG runtime with resumable Kotlin coroutine workflows over privacy-tainted ArtifactRef handles, decoupling the inference host from ProjectStore via EditProposal, and de-risking native .so collisions.

File 1: docs/ARCHITECTURE.md
Symbiotic architecture

Proposed for review · 27 December 2026

Code baseline 32a2bcb · Integration plan and device tests

A clean installation on a Pixel or Xiaomi should be able to obtain a compatible model, answer a new prompt offline and switch engines without restarting. An agent, a voice session and an editor job should all submit work through the same typed client interface. The user can permit a paired Mac to handle a specific stage that exceeds the phone’s capabilities. No external service is required for the phone baseline.

This document describes the proposed system. The current APK does not meet that acceptance test.
Where the path breaks today

Boundary
	

What the baseline does
	

Change required

[suspicious link removed] and [suspicious link removed]
	

Constructs eight concrete adapters. No starter LLM is planned, installed or tested.
	

Start one inference host and reconcile unified inventory sources before selecting a model.

[suspicious link removed] and [suspicious link removed]
	

Service kind identifies a configured adapter. Speech defaults to host first. There is no general text-generation job contract or shared data handle.
	

Introduce content-addressed ArtifactRef handles and a two-mode MeshClient (submit for durable jobs, openSession for live streams) resolved in one place.

[suspicious link removed] and [suspicious link removed]
	

Some calls use the orchestrator. Others call adapters directly. Xybrid has manual model loading and speech inference.
	

Move model acquisition, slot reservation and execution behind the host. Keep protocol and JNI calls inside RuntimePlugin adapters.

[suspicious link removed]
	

Validates command batches in memory. Undo restores old revisions. The app lacks a durable link from inference completion to an edit.
	

Bridge validated model output into ProjectStore through an immutable EditProposal carrying target revision and Receipt, rejecting stale overwrites and making replay idempotent.

For example, the current speech path is MeshViewModel → SymbioticOrchestrator.synthesizeSpeech → Voicebox or Xybrid. Manual downloads go directly from MeshViewModel to XybridOnDeviceAdapter.downloadAndLoadModel. ComfyUI’s queue belongs to the remote workflow server. Extending the mesh means giving these paths a common admission, resource-lease and lifecycle policy while keeping domain consumers decoupled from engine internals.

A successful endpoint probe answers whether a service responds. An installed model requires a verified bundle. A usable provider requires a successful load and inference on the relevant device and build. Record each observation separately.
Reuse decision

Use the December 27 AI Mesh: unified Android inference substrate survey for execution design. Use One plan to rule them for project mutation and rendering. They solve different parts of the same workflow.

Own the thin core contracts (core:contracts), the runtime plugin SPI (core:spi) and the single host admission and lease authority directly inside Symbiotic rather than stitching multiple upstream domain models together. Evaluate PolyEngineInfer for concrete leaf engine adapters, OnDeviceAi for resumable HTTP download utilities and TinyAI for catalog discovery and metadata parsing. Use Harnex and EdgeDroid strictly as design references or donors of small, separable Android lifecycle and handle-isolation primitives where they simplify Symbiotic’s own host. The source comparison identifies what to import, adapt or decline. Reuse upstream libraries and selected code where the interfaces, native packaging, tests and licenses permit it. No entire application becomes the parent of Symbiotic.

Cutchemist and AiClipStudio are high-level references only. Exclude their code, build logic, patches, generated catalogs, private model URLs and sibling-checkout requirements. The abandoned local integration is outside this proposal and must be removed before the first implementation build. No other app’s private storage is a prerequisite.
One execution owner

The existing AI Mesh remains the application entry point. Replace ad-hoc adapter calls with MeshClient and make SymbioticOrchestrator a pure consumer of the inference host.

Two execution modes share one resource authority:

    Durable jobs (MeshClient.submit) handle discrete requests and workflow stages with idempotency keys, SQLite milestone journaling, ephemeral typed delta streams and durable Receipt records.
    Live sessions (MeshClient.openSession) handle low-latency duplex media and turn loops (microphones, cameras, streaming speech and avatars) with bounded backpressure and zero per-packet disk churn, while drawing memory and accelerator leases from the same host arbiter.

The inference host remains ignorant of video-editing beats and project commands. Multi-step workflows compose in Kotlin coroutines over content-addressed ArtifactRef handles and deterministic idempotency keys rather than running inside a custom host DAG engine. Remove competing call paths as each capability migrates.

flowchart TD

    A[Agents and domain consumers] --> C[Typed MeshClient: submit / openSession]

    B[Editor workflows and live sessions] --> C

    S[(ArtifactStore: digests + PrivacyScope)] --- C

    C --> D[Inference Host: admission, journal and lease arbiter]

    F[InventorySources and verified probes] --> D

    D --> G[Android RuntimePlugins: in-process or :inference worker]

    D -->|Permitted stage and scope only| H[Paired Mac]

    G --> I[Typed outputs, deltas and Receipts]

    H --> I

    I --> J[Requesting consumer]

    I -->|Structured output + Receipt| P[Orchestrator ProposalBridge]

    P -->|EditProposal| K[ProjectStore]

    K --> L[CompositionCompiler]

    L --> M[Media3 preview and export]



Owner
	

Responsibilities
	

Boundary

Mesh client and contracts (core:contracts)
	

Typed Operation (input, incremental delta, final output), LiveSessionSpec, ArtifactRef, PrivacyScope, deadline, identity, cancellation and Receipt
	

No native handles, private file paths, vendor SDK types or ProjectStore schemas

Artifact store
	

Content-addressed local payloads, scoped ParcelFileDescriptor access, reference-counted retention and automatic downstream PrivacyScope inheritance
	

Derived artifacts inherit the strictest privacy scope of their inputs (DEVICE_ONLY taints descendants)

Application orchestrator and ProposalBridge
	

Composes multi-step workflows with Kotlin structured concurrency and deterministic idempotency keys; wraps validated structured output and Receipt into EditProposal
	

No native model loading, independent retry queue or direct adapter invocation

Inference host
	

Validates requests, journals durable job milestones, resolves eligible providers and arbitrates coarse compute slots plus LRU model residency across jobs and live sessions
	

One authority per deployment; identical admission policy applies to direct, pinned, live and retried work

Inventory and bundle installer
	

Read-only InventorySource unifying managed manifests with SDK-managed or system assets; ManagedBundleInstaller for verified download, staging, atomic activation and rollback
	

Incomplete or unverified bundles remain invisible to routing

Runtime plugin (core:spi)
	

probe, load, isolated execute or stream session, explicit CancelDisposition, unload and reporting the actual backend
	

Cannot independently admit work, retain hidden cross-session state, transmit inputs externally or swap the selected model

Project domain and Media3
	

Validate EditProposal against pinned beat revision, preserve divergent conflicts, maintain undo/redo history, compile the beat document and render it
	

Model output proposes edits; only ProjectStore commits them

Start with one application-owned host and an instrumented test client in the installed Android package. Where native engines carry colliding shared libraries (such as incompatible libonnxruntime.so builds) or uninterruptible JNI calls, host those RuntimePlugin implementations inside an internal android:process=":inference" bound worker service within the same APK, passing ArtifactRef payloads via scoped ParcelFileDescriptor handles so a wedged or crashing native worker can be reaped cleanly without killing the editor or ProjectStore. Expose an external, permission-guarded Binder interface across APKs later only if multiple installed packages require shared weights and scheduling.
One request from start to finish

Take a voice request to rewrite a beat while an export is pending.

    The caller stores the recorded voice note in ArtifactStore as ArtifactRef(privacyScope = DEVICE_ONLY). SymbioticOrchestrator captures (projectId, beatId, baseRevision, baseBeatDigest) and starts a suspend workflow with a stable workflowId.
    Step 1 submits a typed transcription job with deterministic key hash(workflowId, "transcribe", audioRef.digest) and DEVICE_ONLY placement. The host admits the request within pending count and byte limits—or returns a typed overload rejection—without reserving accelerator memory while queued.
    The resolver filters providers by operation, privacy scope, verified bundle status, device probe history and slot availability. Missing starter weights coalesce onto one shared installation task.
    When the active export or competing heavy work yields a compute slot, the host grants a slot permit and model residency lease to the selected speech plugin. The plugin writes a transcript ArtifactRef (which automatically inherits DEVICE_ONLY) and records its Receipt.
    Step 2 submits a text-generation job keyed by hash(workflowId, "rewrite", transcriptRef.digest, baseBeatDigest) requesting a structured JSON edit schema. The UI observes live token deltas() from an ephemeral in-memory flow without SQLite write amplification, while durable job milestones update in the journal.
    Upon validation of the final structured response, ProposalBridge constructs an EditProposal pairing the proposed command batch, (projectId, beatId, baseRevision, baseBeatDigest) and the generation Receipt.
    ProjectStore checks the current beat state. If baseRevision and baseBeatDigest still match, accepting the proposal commits one atomic undo step linked to receipt.jobId. If the user edited the beat while inference ran, ProjectStore parks the EditProposal as a reviewable conflict without overwriting the newer text.
    If the app process dies mid-workflow and restarts, re-running the coroutine workflow with workflowId hits the committed transcription Receipt immediately without re-running speech inference, resumes at text generation and deduplicates commit application in ProjectStore by receipt.jobId.

The system answers standalone agent requests and live conversation turns through the same MeshClient without touching ProjectStore. Tool execution and agent permissions stay with the calling application.
Editing and rendering

Keep the beat list and role-based media references. Audio determines beat duration where available. Cutaways replace picture intervals. A command batch validates and commits as a unit. AI edits enter review through EditProposal before acceptance. Undo and redo must produce fresh, increasing revisions and replay must preserve branching history.

[suspicious link removed] produces a pure specification. [suspicious link removed] supplies the shared render description to preview and export. Keep the existing support for picture-in-picture and a music bed. The original plan limited sequences while preview support was uncertain. The repository records Pixel testing for the expanded cases in [suspicious link removed]. Preserve its seek and end-of-stream regression cases. Repeat frame comparisons on both devices with generated media.

The first delivery needs test access, progress, cancellation and inspectable results. New editor screens and a model storefront can wait.

File 2: docs/ANDROID_INFERENCE_INTEGRATION.md
Android inference integration plan

Proposed for review · 27 December 2026 · Architecture and current wiring

First proof: install Symbiotic on the Pixel 11 Pro XL and Xiaomi 15T Pro (DIMENSITY). Let the installed app provision compatible small models. Disconnect the Mac and disable networking. Send a fresh request on engine A, switch to engine B, send a second request and switch back to engine A. Show the actual model digest, backend and output for each run. The phones must remain usable when the test client exits.

This is a design and test plan. None of the gates below is signed off by this document. The first implementation change is to remove the abandoned local composite build and its dependency and packaging overrides, then enforce a CI native-library audit (apkanalyzer and readelf -d) that fails the build on unisolated duplicate SONAMEs (libonnxruntime.so, libc++_shared.so, libomp.so). Preserve unrelated edits. Start from a checkout that builds without another application’s source tree.
External components

The AI Mesh: unified Android inference substrate survey identified five Android projects worth evaluating. Links below identify the upstream revisions reviewed for this proposal. To avoid complexity collapse from stitching incompatible domain models together, Symbiotic owns core:contracts, core:spi and its host scheduler directly; upstream repositories are evaluated strictly as leaf adapters, isolated utilities or reference patterns.

Upstream
	

Scoped reuse experiment
	

Reject or isolate when

PolyEngineInfer
	

Adapt the LiteRT-LM and llama.cpp wrappers behind Symbiotic’s RuntimePlugin SPI first. Test ONNX GenAI once SONAME isolation is verified; evaluate ExecuTorch only when a target model requires it.
	

Native execution outlives cancellation without reporting UNACKNOWLEDGED_NEEDS_REAP, sessions share mutable KV or decoder state, or tokens drop under load.

OnDeviceAi
	

Reuse or adapt HTTP range-download, ETag/validator check and WorkManager progress helpers inside ManagedBundleInstaller.
	

Resume appends bytes after an upstream revision change or any fallback path returns canned example text. Only verified engines may emit outputs.

TinyAI
	

Reuse compatible pagination and Hugging Face metadata parsing for optional catalog discovery feeding candidate inspection.
	

A file extension or model card alone marks a bundle runnable. Require a complete manifest, verified digests and a passing device probe.

Harnex
	

Reference its memory-trim, warm-residency and Binder client-death handling patterns while building Symbiotic’s host. Do not import a full text-centric host queue beneath Symbiotic.
	

Importing code drags in a second job scheduler, ties scheduling to a single text decoder or couples core contracts to an upstream app module.

EdgeDroid SDK
	

Reference its opaque handle isolation at the JNI boundary if helpful for LoadedModel wrappers. Do not import its plugin registry.
	

Any imported routing helper bypasses Symbiotic’s single capability, privacy and hardware resolver.

Selection and native packaging rule. Do not layer an upstream scheduler, provider registry or download coordinator beneath Symbiotic’s own equivalents. Prefer released Maven artifacts with stable ABIs where they fit RuntimePlugin cleanly; any copied source adaptation requires a local owner, minimal surface area and a recorded upstream revision and license notice.

The earlier local build packaged two incompatible ONNX Runtime binaries under libonnxruntime.so. packagingOptions.pickFirst is prohibited for conflicting native engines. Either verify a single shared native binary across all in-process consumers on arm64-v8a, or run conflicting native plugins inside Symbiotic’s internal android:process=":inference" worker process behind ParcelFileDescriptor and ArtifactRef transport.
Model acquisition and runtime support

Separate inventory reporting from bundle installation:

    Every asset provider implements a read-only InventorySource reporting verified model descriptors, capabilities, digests or SDK asset versions and local disk footprint. This puts ManagedBundleInstaller, SDK-managed Xybrid assets and Android system providers in one unified inventory without forcing SDK-internal files through Symbiotic’s HTTP downloader.
    ManagedBundleInstaller owns an app-curated catalog of reviewed manifests. Discovery results remain untrusted candidates until every required file role, license/redistribution term, runtime constraint and SHA-256 digest is pinned. No private object store or pre-existing laptop cache is assumed.

Target
	

Initial candidate
	

What must be demonstrated

Primary local text (Engine A)
	

Qwen3 0.6B with LiteRT-LM
	

Pin a compatible conversion, cold-load it and decode unseen prompts offline on both phones.

Independent local text (Engine B)
	

Small GGUF quantization (Qwen2.5 or Qwen3 0.5B–0.6B) through llama.cpp for Android
	

Independent C/C++ runtime with no libonnxruntime.so conflict against Xybrid. Verify chat template, tokenizer, memory footprint and Gate 3/4 A → B → A switching against LiteRT-LM.

Conditional third text engine
	

Qwen2.5 0.5B Instruct with ONNX Runtime Mobile / GenAI
	

Qualify only after verifying ABI coexistence with Xybrid’s ONNX binary or running inside the :inference worker process. Confirm graph operators, KV cache loop and tokenizer.

Speech and vision
	

Existing Xybrid speech adapter, Android system providers where available, task-specific LiteRT or ONNX graphs
	

Route loads, slot leases and unloads through the host. Surface SDK-managed assets via InventorySource to prevent duplicate downloads.

Expose a bundle-inspection call that diagnoses incompatibility explicitly (unsupported operator, mismatched tokenizer, raw training checkpoint, missing companion file or unsupported SoC delegate). The plan does not promise arbitrary weights can run on arbitrary phones.

First launch. Detect ABI, Android version, SoC, free storage, total RAM and accelerator delegates. Select a reviewed small starter bundle and report planned byte counts through the test client. Begin download automatically when network policy and free space (staging plus final size) permit. Persist progress, retry state and failure causes across restarts using Android background work owned by ManagedBundleInstaller. Defer large optional packs.

Install. Resolve a versioned manifest listing model family, supported operations, file roles, SHA-256 digests, byte sizes, tokenizer/processor config, context bounds, quantization/dtype and compatible plugin versions. Coalesce concurrent requests by digest. Stage downloads privately, verify ETag / If-Range validators on resume and restart cleanly if the remote file changed or the server ignores byte ranges. Verify all file digests before atomic directory rename into active inventory. Route user-selected local file imports through identical manifest and digest checks.

Swap. Register RuntimePlugin implementations at build time; discover verified bundles as data. Before activating a new default bundle, load it in an isolated probe session and pass a deterministic smoke check, then flip the default binding atomically. Pin each admitted attempt to its resolved bundle digest. Drain active leases before unloading weights or deleting superseded files. Where memory allows only one heavy model resident, drain active leases first, unload, load the target and roll back to the previous verified binding on smoke-check failure. An explicit ModelPin fails visibly when unavailable rather than silently substituting another model.
Typed execution

Consumers interact exclusively through core:contracts using content-addressed ArtifactRef handles and typed operations. Incremental streaming payloads carry their own compile-time delta type D and stream over an ephemeral hot Flow, keeping token and media streaming separate from durable SQLite lifecycle milestones.

@JvmInline value class Digest(val sha256Hex: String)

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



Operation
	

Input (I)
	

Incremental delta (D)
	

Final result (O)

Generate text
	

Prompt, context bound, optional JSON/structured schema
	

Ordered text tokens
	

Validated text or structured payload + ArtifactRef (domain-agnostic; editor EditProposal wrapping stays in app domain)

Transcribe
	

Audio ArtifactRef, format, language hint
	

Partial transcript hypotheses
	

Timestamped transcript ArtifactRef and segments

Synthesize
	

Text, voice ID and sampling parameters
	

PCM audio chunks
	

Audio ArtifactRef and duration

Detect scenes
	

Video/frame ArtifactRef batch and timestamps
	

Bounded frame observations
	

Scene intervals and metadata ArtifactRef

Animate portrait
	

Portrait ArtifactRef, audio ArtifactRef and timing
	

Progress or preview frame refs
	

Video ArtifactRef and A/V sync report
Durable queue, live sessions and recovery

    Idempotent job admission (submit). Every job carries (callerId, idempotencyKey), operation ID, input digests, effective PrivacyScope, deadline, priority, persistence class, allowed execution locations, optional ModelPin and optional WorkflowHint(groupId, workflowDeadlineMs, remainingStages). Matching (callerId, idempotencyKey, payloadDigest) attaches to the existing job; key reuse with mismatched payload fails immediately.
    Backpressure without premature memory holds. Bound pending jobs by count and ArtifactStore staging bytes per caller and globally. Reject oversized inputs or return a typed overload response while preserving control capacity for cancellation and completion. Queued jobs hold zero native model or accelerator reservations.
    Lightweight milestone journaling. Persist durable job state transitions (accepted → waiting_install → ready → reserved → running → terminal) and committed output ArtifactRef receipts in SQLite. Keep incremental deltas() in bounded memory buffers so 40+ token/s decoding or audio synthesis does not thrash flash storage. On process restart, reconcile interrupted running attempts before bounded retry and do not re-execute already committed jobs.
    Lease-governed live sessions (openSession). Real-time conversations, camera transforms and live avatars acquire a host slot and residency lease through openSession rather than polling the batch journal. Each session port defines bounded buffer capacity, clock alignment and explicit drop policy (for example, drop-oldest preview frame with telemetry counters vs. ordered audio/token streams with explicit barge-in reset). Closing or losing the last session owner stops native streaming and writes one summary Receipt.
    Honest cancellation. cancel() signals native stop. The host retains the job’s slot permit and model memory accounting until the plugin returns STOPPED_CLEANLY or the :inference worker process is reaped after a bounded grace timeout (UNACKNOWLEDGED_NEEDS_REAP). Late emissions from retired attempts are discarded.

Resumable workflows without a host DAG engine

Multi-stage pipelines do not require a custom graph DSL, cycle validator or intermediate buffer manager inside the inference host. Instead, SymbioticOrchestrator composes stages using standard Kotlin structured concurrency (coroutineScope and async), ArtifactStore references and deterministic per-stage idempotency keys.

flowchart LR

    Clip[Clip ArtifactRef] -->|Media3 demux| Audio[Audio ArtifactRef]

    Clip -->|Media3 extract| Frames[Frames ArtifactRef]

    Audio -->|MeshClient.submit| Transcript[Transcript ArtifactRef]

    Frames -->|MeshClient.submit| Scenes[Scenes ArtifactRef]

    Transcript --> Context[Orchestrator context]

    Scenes --> Context

    Context -->|MeshClient.submit| StructuredOut[Validated JSON + Receipt]

    StructuredOut -->|ProposalBridge| Proposal[EditProposal -> ProjectStore]



    Crash-resumable replay. Computing each stage’s idempotencyKey from hash(workflowId, stageName, inputDigests) means re-invoking the suspend function after process death immediately recovers already-committed stages (such as Transcript) from the host journal with zero duplicate inference, then executes remaining stages.
    Structural privacy propagation. Whenever ArtifactStore records an output derived from input ArtifactRef handles, the output inherits DEVICE_ONLY if any ancestor was DEVICE_ONLY. Downstream stages cannot accidentally leak private local transcripts or frames to a remote peer.
    Reference-counted cleanup. ArtifactStore retains stage outputs while referenced by an active workflow, pending EditProposal or durable receipt window, then reclaims unreferenced blobs cleanly on failure or cancellation.
    Live stream synchronization. For multi-port live sessions (openSession), enforce per-port timestamps, bounded jitter windows and explicit barge-in Epoch IDs so stale tokens or PCM frames from an interrupted turn cannot bleed into the next turn. See MediaPipe synchronization and AgentFlow graph design as structural references.

Scheduling and resource arbitration

Android unified memory (UMA) and vendor NPU/GPU drivers (mmap pages, DMA-BUF heaps) rarely expose exact per-pool byte accounting to user space. Avoid brittle analytical multi-pool byte formulas in favor of coarse slot permits, a single LRU residency manager and empirically verified co-residency pairs. Start with 1 × HEAVY_COMPUTE slot active at a time to establish a repeatable baseline.

    Filter. Check PrivacyScope, allowedLocations, operation support, verified bundle state, passing device probe, ModelPin, deadline feasibility and device storage/memory health on every initial route, retry, fallback or peer offload.
    Rank. Score eligible providers using measured cold-load cost, warm residency state, queue wait, WorkflowHint deadline slack and per-caller fairness aging so background jobs progress without starving interactive turns.
    Reserve. Atomically acquire the operation’s SlotClass permit (HEAVY_COMPUTE or LIGHT_STREAM) together with a lease on the LoadedModel inside the LRU residency manager. Evict idle unleased models before loading a new heavy bundle. Allow two models (for example, a streaming speech model and a small text LLM) to hold concurrent residency and permits only when (deviceModel, pluginA, digestA, pluginB, digestB) appears in the measured co-residency allowlist.
    Adapt. On Android onTrimMemory callbacks or elevated PowerManager thermal status, evict unleased cached weights immediately, clamp concurrency back to 1 × HEAVY_COMPUTE slot and require sustained recovery before re-enabling co-residency. Adjust context bounds only within the caller’s explicitly permitted range; otherwise defer or fail cleanly.
    Measure. Persist per-device profiles (build fingerprint, driver/delegate, bundle digest, cold load ms, prefill/decode rates, peak PSS + native heap, thermal delta) to drive ranking and co-residency qualification.

Use Band, Triton’s rate limiter and MLC as scheduling references while keeping Symbiotic’s Android host as the sole admission authority.
Eight integrations by architectural role

Group the eight integrations by their exact boundary role so consumer storage features do not leak into the inference host, and keep provider identity explicit in every Receipt. Passing a local substitute certifies the local capability under its own plugin ID; it does not certify an absent external endpoint.

Integration
	

Architectural role and phone path
	

Evidence required

Xybrid
	

In-process provider plugin (RuntimePlugin). Exposes SDK-managed speech assets via InventorySource; routes load, execution and unload leases through the host.
	

Cold-load and run ASR and TTS, release unleased memory and reopen offline in the installed APK without SONAME conflicts.

Voicebox
	

Optional remote provider plugin. Falls back to a qualified local TTS/ASR plugin when unreachable or disallowed by DEVICE_ONLY.
	

Synthesize an unseen sentence, play or loop back and transcribe distinctive words locally; certify the Voicebox endpoint separately when online.

ComfyUI
	

Optional remote template provider. Invert integration: map explicitly supported Symbiotic image/video operations onto pinned ComfyUI workflow templates rather than parsing arbitrary ComfyUI JSON graphs into local tasks.
	

A fresh prompt and seed yield a validated media ArtifactRef and receipt; unsupported template parameters fail fast before submission.

LocAvatar
	

Provider plugin + live session endpoint. Supports offline talking-head submit jobs and openSession avatar rendering when weights pass device probe.
	

Drive a fresh portrait with synthesized voice, inspect motion continuity and measure A/V lip-sync offset separately from protocol handshake.

StreamingSwap
	

Live frame transform plugin (openSession). Enabled only when a verified local or explicitly permitted peer engine and weights exist.
	

Measure actual frame transformation, temporal continuity, dropped-frame counters and end-to-end latency. Relay, echo or bare socket open fails.

Sophon Realtime
	

Composite live turn pipeline (openSession). Coordinates streaming ASR → text generation → streaming TTS under one turn epoch and shared residency lease.
	

Interrupt playback mid-turn (barge-in). Measure stop latency and confirm zero stale tokens or PCM buffers leak into the following turn.

Open Notebook
	

Domain consumer of MeshClient. Owns its own local SQLite/FTS notebook storage, chunking and citation spans in an app/feature module; submits embedding and generation jobs to MeshClient.
	

Ingest a unique document, restart offline, query a specific fact and return the grounded answer with matching source character spans.

AIRI
	

Domain consumer of MeshClient. Owns explicit multi-session conversation history; consumes MeshClient generation and speech operations.
	

Reference an earlier turn, cancel an in-flight response and verify zero context bleed across two concurrent AIRI sessions.

No service is presumed to be running on the laptop. Report unreachable external endpoints as unavailable and record local provider passes under their actual plugin IDs.
When the phone may use the Mac

Execution defaults to ON_DEVICE and ArtifactRef privacy defaults to DEVICE_ONLY. Model manifest and weight downloads obey their own network policy and grant zero authority to transmit user prompts or media. The paired 128 GB Mac acts as an optional peer provider for a single stage only when all three conditions hold:

    RequestOptions.allowedLocations explicitly includes PAIRED_MAC.
    Every input ArtifactRef to that stage carries PrivacyScope.PAIRED_PEER_ALLOWED (meaning no DEVICE_ONLY ancestor taints the input).
    Measured local hardware, memory or missing runtime support prevents local execution within deadline.

Before transmitting, log the unmet local constraint, authenticated peer identity, operation ID, input digests and output contract. Transfer only the stage’s scoped ArtifactRef streams over an authenticated, encrypted peer channel. Verify the returned payload digest, remote model digest and attempt ID before committing one Receipt. Propagate cancel() across the peer channel. A peer timeout, disconnect or pairing failure fails or retries locally within policy; it does not authorize public cloud fallback.
Seven implementation gates

Run each gate on both physical devices (Pixel 11 Pro XL and Xiaomi 15T Pro) using the installed user APK, test-owned media and a separate instrumented test client. Do not pre-seed private app storage, return canned outputs or count an emulator as a device pass. Record each phone independently as passed, failed, blocked or untested.

Gate
	

Deliverable
	

Required device proof

1. Establish the sole execution owner
	

Clean standalone build, CI native SONAME collision check, Symbiotic-owned core:contracts + core:spi and one bounded host scheduler (submit + openSession lease arbiter). Remove direct adapter bypasses on migrated paths.
	

Trace a fresh request from client to host. Saturate pending limits to observe typed overload, responsive cancellation with CancelDisposition and idempotent deduplication on retry. Confirm zero duplicate unisolated .so clashes in the packaged APK.

2. Provision on startup
	

Unified InventorySource, ManagedBundleInstaller, free-space checks, WorkManager resume and atomic digest verification.
	

Cold-start with empty storage. Interrupt a download, kill and relaunch the app, and verify completed SHA-256 activation. Test corrupt partial bytes, insufficient disk space and a mutated remote file; confirm broken bundles stay unroutable.

3. Run offline
	

Qualify LiteRT-LM (Qwen3 0.6B) and llama.cpp (GGUF) offline text plugins; qualify ONNX Runtime text if SONAME coexistence or :inference worker isolation is enabled.
	

Disable networking and disconnect the Mac. Cold-start each engine with distinct unseen prompts. Verify input-dependent answers, Receipt digests, plugin IDs and actual hardware backends on both phones.

4. Switch models cleanly
	

Per-request ModelPin, LRU residency manager, isolated per-call KV state, lease draining, :inference worker reaping (if used) and corrupt-update rollback.
	

Execute A → B → A (LiteRT-LM ↔ llama.cpp) in one app session without restart. Trigger a default swap while an active request drains, cancel a concurrent request, verify an unavailable ModelPin fails explicitly and confirm zero cross-session prompt bleed.

5. Execute a resumable media workflow
	

Coroutine workflow over ArtifactRef handles, deterministic stage idempotency keys, ProposalBridge → EditProposal revision checks and Media3 render parity.
	

Run clip → parallel ASR + scene detection → structured beat proposal. Kill the process after ASR finishes, relaunch with the same workflowId and verify ASR recovers from its journaled Receipt without re-inference. Verify divergent user edit conflict preservation plus preview/export parity.

6. Qualify role-tiered integrations and pressure
	

Run the eight integrations by role (Providers, openSession pipelines, Domain consumers) alongside concurrent interactive + background media load.
	

Report local plugins and named external endpoints separately. Exercise barge-in cancellation on Sophon, thermal/memory trim adaptation (onTrimMemory), process death recovery and explicit reporting of any blocked external integration.

7. Prove privacy-scoped Mac offload
	

Authenticated peer stage transport gated by ArtifactRef.privacyScope and allowedLocations.
	

Re-verify the offline local baseline with the Mac powered off or disconnected. Prove a job with a DEVICE_ONLY ancestor rejects PAIRED_MAC even if pinned. Permit one oversized PAIRED_PEER_ALLOWED stage, interrupt the link mid-run and verify clean recovery and single-commit provenance.
Evidence to keep

For every gate run, archive build commit, APK native-library manifest, device model and OS fingerprint, plugin and bundle digests, requested vs. actual backend, placement reason, queue wait, cold load time, time-to-first-token or frame, end-to-end latency, peak PSS/native memory, thermal status transitions, cancellation latency (CancelDisposition) and validation result. Store input and output SHA-256 digests with test-owned fixtures while excluding private user prompts, credentials and personal media from routine logs.

Benchmark identical fixtures across three progressive scheduler modes: (1) single active HEAVY_COMPUTE slot FIFO, (2) deadline-slack priority with caller aging and warm-model affinity, and (3) empirically allowlisted co-residency (for example, LIGHT_STREAM speech alongside HEAVY_COMPUTE text). Separate cold-load and warm-resident distributions, reporting sample counts, p50/p95 latencies, missed deadlines, dropped-frame counters, output quality checks and post-drain memory retention. Ship the simplest policy that satisfies the measured device workload; any optimization that degrades output validity or weakens privacy-scope or lease invariants fails review.
