# Symbiotic architecture

**Proposed for review · 27 December 2026**
Code baseline [32a2bcb](https://github.com/rpmred/Symbiotic/commit/32a2bcb3bf66db1538de0886a9ebd5e4a7f6197e) · [Integration plan and device tests](ANDROID_INFERENCE_INTEGRATION.md)

A clean installation on a Pixel or Xiaomi should be able to obtain a compatible model, answer a new prompt offline and switch engines without restarting. An agent, a voice session and an editor job should all submit work through the same typed interface. The user can permit a paired Mac to handle a specific stage that exceeds the phone’s capabilities. No external service is required for the phone baseline.

This document describes the proposed system. The current APK does not meet that acceptance test.

## Where the path breaks today

| Boundary | What the baseline does | Change required |
| --- | --- | --- |
| [Application startup](../app/src/main/kotlin/ai/symbiotic/app/SymbioticApplication.kt) and [container](../app/src/main/kotlin/ai/symbiotic/app/SymbioticContainer.kt) | Constructs eight concrete adapters. No starter LLM is planned, installed or tested. | Start one inference host and reconcile the on-disk inventory before selecting a model. |
| [Capability contracts](../core/contracts/src/main/kotlin/ai/symbiotic/core/contracts/CapabilityContracts.kt) and [registry](../core/registry/src/main/kotlin/ai/symbiotic/core/registry/ServiceMeshRegistry.kt) | Service kind identifies a configured adapter. Speech defaults to host first. There is no general text-generation job contract. | Retain endpoint configuration. Resolve typed operations against eligible providers in a single place. |
| [Mesh consumer](../app/src/main/kotlin/ai/symbiotic/app/ui/mesh/MeshViewModel.kt) and [Xybrid](../adapter/xybrid/src/main/kotlin/ai/symbiotic/adapter/xybrid/XybridOnDeviceAdapter.kt) | Some calls use the orchestrator. Others call adapters directly. Xybrid has manual model loading and speech inference. | Move model acquisition and execution behind the host. Keep protocol-specific calls at the adapter boundary. |
| [Project store](../core/domain/src/main/kotlin/ai/symbiotic/core/domain/ProjectStore.kt) | Validates command batches in memory. Undo restores old revisions. The app lacks a durable link from inference completion to an edit. | Persist the target revision and receipt, reject stale results and make application idempotent. |

For example, the current speech path is `MeshViewModel → SymbioticOrchestrator.synthesizeSpeech → Voicebox or Xybrid`. Manual downloads go directly from `MeshViewModel` to `XybridOnDeviceAdapter.downloadAndLoadModel`. ComfyUI’s queue belongs to the remote workflow server. Extending the mesh means giving these paths a common admission and lifecycle policy while retaining the existing typed consumers.

A successful endpoint probe answers whether a service responds. An installed model requires a verified bundle. A usable provider requires a successful load and inference on the relevant device and build. Record each observation separately.

## Reuse decision

Use the December 27 *AI Mesh: unified Android inference substrate* survey for execution design. Use *One plan to rule them* for project mutation and rendering. They solve different parts of the same workflow.

Evaluate **Harnex** first as a source of reusable Android admission, job and lifecycle code. Evaluate **EdgeDroid** for the runtime plugin boundary and **PolyEngineInfer** for concrete engine adapters. Use **OnDeviceAi** and **TinyAI** for provisioning and discovery. The [source comparison](ANDROID_INFERENCE_INTEGRATION.md#external-components) identifies what to import, adapt or decline. Reuse upstream libraries and selected code where the interfaces, tests and licenses permit it. No entire application becomes the parent of Symbiotic.

Cutchemist and AiClipStudio are high-level references only. Exclude their code, build logic, patches, generated catalogs, private model URLs and sibling-checkout requirements. The abandoned local integration is outside this proposal and must be removed before the first implementation build. No other app’s private storage is a prerequisite.

## One execution owner

The existing AI Mesh remains the application entry point. Extend its contracts and make the orchestrator a consumer of the selected inference host. The host owns scheduling, provider selection, model lifetime and job history. If a selected upstream component provides one of those functions, it owns that function here. Remove competing call paths as each capability migrates.

```mermaid
flowchart TD
    A[Agents and tests] --> C[Typed mesh client]
    B[Editor and live sessions] --> C
    C --> D[Job admission and journal]
    D --> E[Ready work and resource reservations]
    F[Verified catalog and device probes] --> E
    E --> G[Android runtime plugins]
    E -->|Permitted stage only| H[Paired Mac]
    G --> I[Validated results and receipts]
    H --> I
    I --> J[Requesting consumer]
    I -->|Proposed edit| K[ProjectStore]
    K --> L[Composition compiler]
    L --> M[Media3 preview and export]
```

| Owner | Responsibilities | Boundary |
| --- | --- | --- |
| Mesh client and contracts | Typed operation, input and output schemas, privacy policy, deadline, identity, cancellation and observation | No native handles, private paths or vendor SDK types in callers |
| Application orchestrator | Chooses the workflow, gathers context and requests approval for edits | No native model loading, queue or independent retry loop |
| Inference host | Validates requests, journals durable work, resolves dependencies, chooses providers and grants leases | One authority per deployment. The same policy applies to direct, pinned and retried requests. |
| Model catalog and provisioner | Discovery, pinned bundle metadata, verified installation, update and rollback | One inventory, including explicit entries for system or SDK-managed assets |
| Runtime plugin | Probe, load, create isolated sessions, execute, stream, cancel, release and report the actual backend | Cannot independently admit more work, send inputs elsewhere or change the selected model |
| Project domain and Media3 | Validate edits, maintain history, compile the beat document and render it | Model output can propose commands. Only the project writer can accept them. |

Start with one in-process host and a test client in the installed Android package. If multiple APKs need a shared inventory, move the same owner behind an authorized, versioned Binder interface. Derive identity from the caller, pass scoped file descriptors for large buffers, and track client death. A library linked independently into several apps would give each app separate storage and scheduling. Keep native workers subordinate to the owner.

## One request from start to finish

Take a voice request to rewrite a beat while an export is pending.

1. The caller submits a typed transcription request with an audio reference, a request ID, a deadline and device-only execution. The mesh records the caller and the beat’s current revision.
2. The host accepts the request within count and byte limits or returns an explicit overload response. The audio stays in app storage. The job carries a scoped reference.
3. The resolver filters providers by operation, input type, policy, model revision, actual hardware support and resource needs. Missing weights create one shared installation dependency. Waiting jobs hold no execution memory.
4. The scheduler reserves resources for the selected transcription engine. The plugin returns a transcript. A text-generation job consumes it and the current script. The caller can observe incremental tokens. Only the validated final result can become a proposed edit.
5. The writer checks the original project, beat, revision and input digest. If they match, accepting the edit creates one undo step. If the user edited the beat during inference, preserve the result separately. Never overwrite the new text.
6. The receipt identifies the model digest, runtime build, actual backend, device, attempts, timings and output digest. A replay after process death can recover the result without applying it twice.

The system can answer an agent’s text request without creating a project. Tool execution and agent permissions stay with the calling application.

## Editing and rendering

Keep the beat list and role-based media references. Audio determines beat duration where available. Cutaways replace picture intervals. A command batch validates and commits as a unit. AI edits enter review before acceptance. Undo and redo must produce fresh, increasing revisions and replay must preserve branching history.

[CompositionCompiler](../core/domain/src/main/kotlin/ai/symbiotic/core/domain/CompositionCompiler.kt) produces a pure specification. [Media3CompositionBuilder](../engine/media3/src/main/kotlin/ai/symbiotic/engine/media3/Media3CompositionBuilder.kt) supplies the shared render description to preview and export. Keep the existing support for picture-in-picture and a music bed. The original plan limited sequences while preview support was uncertain. The repository records Pixel testing for the expanded cases in [Media3RenderSpikeTest](../engine/media3/src/androidTest/kotlin/ai/symbiotic/engine/media3/Media3RenderSpikeTest.kt). Preserve its seek and end-of-stream regression cases. Repeat frame comparisons on both devices with generated media.

The first delivery needs test access, progress, cancellation and inspectable results. New editor screens and a model storefront can wait.
