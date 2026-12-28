# Symbiotic architecture

Written 27 December 2026 against commit 32a2bcb · [Integration plan](ANDROID_INFERENCE_INTEGRATION.md) · [Device gate results](DEVICE_GATES.md)

A clean installation on a Pixel or Xiaomi should be able to obtain a compatible model, answer a new prompt offline and switch engines without restarting. An agent, a voice session and an editor job should all submit work through the same typed client interface. The user can permit a paired Mac to handle a specific stage that exceeds the phone’s capabilities. No external service is required for the phone baseline.

The code now follows this design. It has not yet met that acceptance test: the gates need both phones, and [DEVICE_GATES.md](DEVICE_GATES.md) records what has run where. "Where the path breaks today" describes the application before the change.

## Where the code lives

| Part | Module |
| --- | --- |
| Operations, artifacts, receipts, privacy scopes | `core:contracts` |
| Plugin interface, bundles, inventory | `core:spi` |
| Host, journal, slot arbiter, residency, installer | `core:host` |
| Voicebox, ComfyUI, Sophon, LocAvatar and StreamingSwap plugins, scene detection, voice conversation | `core:providers` |
| Scene detection with a small vision model (LiteRT) | `runtime:scenes` |
| LiteRT-LM (in the `:inference` process), llama.cpp, Xybrid | `runtime:litertlm`, `runtime:llamacpp` and `runtime:llamacpp-engine`, `adapter:xybrid` |
| Resumable workflows and `ProposalBridge` | `core:workflow` |
| Beats, proposals, undo and redo | `core:domain` |
| Notebook and companion chat | `feature:notebook`, `feature:companion` |
| Paired Mac: encrypted channel and the program for the Mac | `core:peer`, `tools:mac-peer` |
| Wiring, storage, background downloads, the test screen | `app` |

## Where the path breaks today

| Boundary | What the baseline does | Change required |
| --- | --- | --- |
| [SymbioticApplication](../app/src/main/kotlin/ai/symbiotic/app/SymbioticApplication.kt) and [SymbioticContainer](../app/src/main/kotlin/ai/symbiotic/app/SymbioticContainer.kt) | Constructs eight concrete adapters. No starter LLM is planned, installed or tested. | Start one inference host and reconcile unified inventory sources before selecting a model. |
| [CapabilityContracts](../core/contracts/src/main/kotlin/ai/symbiotic/core/contracts/CapabilityContracts.kt) and [ServiceMeshRegistry](../core/registry/src/main/kotlin/ai/symbiotic/core/registry/ServiceMeshRegistry.kt) | Service kind identifies a configured adapter. Speech defaults to host first. There is no general text-generation job contract or shared data handle. | Introduce content-addressed ArtifactRef handles and a two-mode MeshClient (submit for durable jobs, openSession for live streams) resolved in one place. |
| [MeshViewModel](../app/src/main/kotlin/ai/symbiotic/app/ui/mesh/MeshViewModel.kt) and [SymbioticOrchestrator](../core/registry/src/main/kotlin/ai/symbiotic/core/registry/ServiceMeshRegistry.kt) | Some calls use the orchestrator. Others call adapters directly. Xybrid has manual model loading and speech inference. | Move model acquisition, slot reservation and execution behind the host. Keep protocol and JNI calls inside RuntimePlugin adapters. |
| [ProjectStore](../core/domain/src/main/kotlin/ai/symbiotic/core/domain/ProjectStore.kt) | Validates command batches in memory. Undo restores old revisions. The app lacks a durable link from inference completion to an edit. | Bridge validated model output into ProjectStore through an immutable EditProposal carrying target revision and Receipt, rejecting stale overwrites and making replay idempotent. |

For example, the current speech path is MeshViewModel → SymbioticOrchestrator.synthesizeSpeech → Voicebox or Xybrid. Manual downloads go directly from MeshViewModel to XybridOnDeviceAdapter.downloadAndLoadModel. ComfyUI’s queue belongs to the remote workflow server. Extending the mesh means giving these paths a common admission, resource-lease and lifecycle policy while keeping domain consumers decoupled from engine internals.

A successful endpoint probe answers whether a service responds. An installed model requires a verified bundle. A usable provider requires a successful load and inference on the relevant device and build. Record each observation separately.

## Reuse decision

Use the December 27 AI Mesh: unified Android inference substrate survey for execution design. Use One plan to rule them for project mutation and rendering. They solve different parts of the same workflow.

Own the thin core contracts (core:contracts), the runtime plugin SPI (core:spi) and the single host admission and lease authority directly inside Symbiotic rather than stitching multiple upstream domain models together. Evaluate PolyEngineInfer for concrete leaf engine adapters, OnDeviceAi for resumable HTTP download utilities and TinyAI for catalog discovery and metadata parsing. Use Harnex and EdgeDroid strictly as design references or donors of small, separable Android lifecycle and handle-isolation primitives where they simplify Symbiotic’s own host. The source comparison identifies what to import, adapt or decline. Reuse upstream libraries and selected code where the interfaces, native packaging, tests and licenses permit it. No entire application becomes the parent of Symbiotic.

Cutchemist and AiClipStudio are high-level references only. Exclude their code, build logic, patches, generated catalogs, private model URLs and sibling-checkout requirements. The abandoned local integration is outside this proposal and must be removed before the first implementation build. No other app’s private storage is a prerequisite.

## One execution owner

The existing AI Mesh remains the application entry point. Replace ad-hoc adapter calls with MeshClient and make SymbioticOrchestrator a pure consumer of the inference host.

Two execution modes share one resource authority:

1. Durable jobs (MeshClient.submit) handle discrete requests and workflow stages with idempotency keys, SQLite milestone journaling, ephemeral typed delta streams and durable Receipt records.
2. Live sessions (MeshClient.openSession) handle low-latency duplex media and turn loops (microphones, cameras, streaming speech and avatars) with bounded backpressure and zero per-packet disk churn, while drawing memory and accelerator leases from the same host arbiter.

The inference host remains ignorant of video-editing beats and project commands. Multi-step workflows compose in Kotlin coroutines over content-addressed ArtifactRef handles and deterministic idempotency keys rather than running inside a custom host DAG engine. Remove competing call paths as each capability migrates.

```mermaid
flowchart TD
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
```



| Owner | Responsibilities | Boundary |
| --- | --- | --- |
| Mesh client and contracts (core:contracts) | Typed Operation (input, incremental delta, final output), LiveSessionSpec, ArtifactRef, PrivacyScope, deadline, identity, cancellation and Receipt | No native handles, private file paths, vendor SDK types or ProjectStore schemas |
| Artifact store | Content-addressed local payloads, scoped ParcelFileDescriptor access, reference-counted retention and automatic downstream PrivacyScope inheritance | Derived artifacts inherit the strictest privacy scope of their inputs (DEVICE_ONLY taints descendants) |
| Application orchestrator and ProposalBridge | Composes multi-step workflows with Kotlin structured concurrency and deterministic idempotency keys; wraps validated structured output and Receipt into EditProposal | No native model loading, independent retry queue or direct adapter invocation |
| Inference host | Validates requests, journals durable job milestones, resolves eligible providers and arbitrates coarse compute slots plus LRU model residency across jobs and live sessions | One authority per deployment; identical admission policy applies to direct, pinned, live and retried work |
| Inventory and bundle installer | Read-only InventorySource unifying managed manifests with SDK-managed or system assets; ManagedBundleInstaller for verified download, staging, atomic activation and rollback | Incomplete or unverified bundles remain invisible to routing |
| Runtime plugin (core:spi) | probe, load, isolated execute or stream session, explicit CancelDisposition, unload and reporting the actual backend | Cannot independently admit work, retain hidden cross-session state, transmit inputs externally or swap the selected model |
| Project domain and Media3 | Validate EditProposal against pinned beat revision, preserve divergent conflicts, maintain undo/redo history, compile the beat document and render it | Model output proposes edits; only ProjectStore commits them |

Start with one application-owned host and an instrumented test client in the installed Android package. Where native engines carry colliding shared libraries (such as incompatible libonnxruntime.so builds) or uninterruptible JNI calls, host those RuntimePlugin implementations inside an internal android:process=":inference" bound worker service within the same APK, passing ArtifactRef payloads via scoped ParcelFileDescriptor handles so a wedged or crashing native worker can be reaped cleanly without killing the editor or ProjectStore. Expose an external, permission-guarded Binder interface across APKs later only if multiple installed packages require shared weights and scheduling.

## One request from start to finish

Take a voice request to rewrite a beat while an export is pending.

1. The caller stores the recorded voice note in ArtifactStore as ArtifactRef(privacyScope = DEVICE_ONLY). SymbioticOrchestrator captures (projectId, beatId, baseRevision, baseBeatDigest) and starts a suspend workflow with a stable workflowId.
2. Step 1 submits a typed transcription job with deterministic key hash(workflowId, "transcribe", audioRef.digest) and DEVICE_ONLY placement. The host admits the request within pending count and byte limits—or returns a typed overload rejection—without reserving accelerator memory while queued.
3. The resolver filters providers by operation, privacy scope, verified bundle status, device probe history and slot availability. Missing starter weights coalesce onto one shared installation task.
4. When the active export or competing heavy work yields a compute slot, the host grants a slot permit and model residency lease to the selected speech plugin. The plugin writes a transcript ArtifactRef (which automatically inherits DEVICE_ONLY) and records its Receipt.
5. Step 2 submits a text-generation job keyed by hash(workflowId, "rewrite", transcriptRef.digest, baseBeatDigest) requesting a structured JSON edit schema. The UI observes live token deltas() from an ephemeral in-memory flow without SQLite write amplification, while durable job milestones update in the journal.
6. Upon validation of the final structured response, ProposalBridge constructs an EditProposal pairing the proposed command batch, (projectId, beatId, baseRevision, baseBeatDigest) and the generation Receipt.
7. ProjectStore checks the current beat state. If baseRevision and baseBeatDigest still match, accepting the proposal commits one atomic undo step linked to receipt.jobId. If the user edited the beat while inference ran, ProjectStore parks the EditProposal as a reviewable conflict without overwriting the newer text.
8. If the app process dies mid-workflow and restarts, re-running the coroutine workflow with workflowId hits the committed transcription Receipt immediately without re-running speech inference, resumes at text generation and deduplicates commit application in ProjectStore by receipt.jobId.

The system answers standalone agent requests and live conversation turns through the same MeshClient without touching ProjectStore. Tool execution and agent permissions stay with the calling application.

## Editing and rendering

Keep the beat list and role-based media references. Audio determines beat duration where available. Cutaways replace picture intervals. A command batch validates and commits as a unit. AI edits enter review through EditProposal before acceptance. Undo and redo must produce fresh, increasing revisions and replay must preserve branching history.

[CompositionCompiler](../core/domain/src/main/kotlin/ai/symbiotic/core/domain/CompositionCompiler.kt) produces a pure specification. [Media3CompositionBuilder](../engine/media3/src/main/kotlin/ai/symbiotic/engine/media3/Media3CompositionBuilder.kt) supplies the shared render description to preview and export. Keep the existing support for picture-in-picture and a music bed. The original plan limited sequences while preview support was uncertain. The repository records Pixel testing for the expanded cases in [Media3RenderSpikeTest](../engine/media3/src/androidTest/kotlin/ai/symbiotic/engine/media3/Media3RenderSpikeTest.kt). Preserve its seek and end-of-stream regression cases. Repeat frame comparisons on both devices with generated media.

The first delivery needs test access, progress, cancellation and inspectable results. New editor screens and a model storefront can wait.
