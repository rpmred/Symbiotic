# Android inference integration plan

**Proposed for review · 27 December 2026** · [Architecture and current wiring](ARCHITECTURE.md)

**First proof:** install Symbiotic on the Pixel 11 Pro XL and Xiaomi 15T Pro (DIMENSITY). Let the installed app provision a small model. Disconnect the Mac and disable networking. Send a fresh request, switch engines, send a second request and switch back. Show the actual model, backend and output for each run. The phones must remain usable when the test client exits.

This is a design and test plan. None of the gates below is signed off by this document. The first implementation change is to remove the abandoned local composite build and its dependency and packaging overrides. Preserve unrelated edits. Start from a checkout that builds without another application’s source tree.

## External components

The *AI Mesh: unified Android inference substrate* survey identified five Android projects worth evaluating. Links below identify the upstream revisions reviewed for this proposal. These are candidates for reuse, with no dependency changes in this commit.

| Upstream | First integration experiment | Reject or adapt when |
| --- | --- | --- |
| [Harnex](https://github.com/daniele21/harnex/tree/e7f046deead73393561120f20dc014337462f4d0) | Exercise its backend SPI, logical jobs, scheduling, memory admission, warm residency and model integrity code in a headless Android host. Test its Binder host if multiple client packages need access. | A single text decoder owns the whole schedule, a disconnected observer cancels shared work, or the core requires the upstream application. |
| [EdgeDroid SDK](https://github.com/sgaikar1/EdgeDroidSdk/tree/5d44c20ed97ec2644e320be6c4ce04727dc8b5e5) | Evaluate its runtime plugin interface and opaque handles as the provider boundary. Register two providers for the same operation. | The first matching plugin wins regardless of eligibility, or an explicit selection bypasses compatibility checks. Keep one resolver. |
| [PolyEngineInfer](https://github.com/FilipFan/PolyEngineInfer/tree/d1f47fc974ddfbd667d4a2a195a34631ccce439b) | Test the LiteRT-LM, ONNX GenAI and llama.cpp adapters independently against that boundary. Evaluate ExecuTorch when a required model needs it. | Native execution outlives cancellation without an acknowledgement, sessions share mutable state, or emitted tokens disappear under load. |
| [OnDeviceAi](https://github.com/GeoSId/OnDeviceAi/tree/4be2ec196e03bf1efe11b1229163e73f52a83b4d) | Evaluate the download repository and worker for unique work, progress and interrupted transfer recovery. | Resume appends bytes from a changed source or inference uses an example response. Only the actual engine may produce results. |
| [TinyAI](https://github.com/YashBhadange2006/TinyAI/tree/18af85d4465896d2d80f74314ce98cafe6570653) | Reuse compatible discovery, pagination and model metadata parsing for a curated catalog and optional Hugging Face search. | A file extension or model card alone marks a model runnable. Require the full bundle and a successful device probe. |

**Selection rule.** Begin with a small Harnex extraction experiment against a direct SDK baseline. If the reusable core passes, extend it with typed media operations. If it cannot own non-text work cleanly, retain only separable components and document which tests failed before choosing another host. Do not run the Harnex queue beneath another mesh scheduler. Apply the same rule to provider registries and download managers.

For each dependency, record the exact source revision, license and notices, transitive native libraries, supported ABIs, build cost, upgrade path and conformance results. Prefer released libraries where they expose the required boundary. A source adaptation needs an owner and a reproducible upstream diff. The earlier local build exposed two different ONNX Runtime binaries under the same Android library name. Inspect the packaged APK and run both consumers against the chosen ABI. A packaging rule that silently picks the first copy is insufficient.

## Model acquisition and runtime support

The initial inventory is an app-owned list of reviewed bundles. A discovery result is a candidate. Promote it to an installable entry only after resolving the upstream revision, redistribution or download terms, every required file and its expected digest. No private object store or pre-existing laptop cache is assumed.

| Target | Initial candidate | What must be demonstrated |
| --- | --- | --- |
| Small local text | [Qwen3 0.6B](https://huggingface.co/litert-community/Qwen3-0.6B) with [LiteRT-LM](https://ai.google.dev/edge/litert-lm/android) | Pin a compatible conversion, cold-load it and decode a new prompt on both phones. |
| Independent text provider | [Qwen2.5 0.5B Instruct](https://huggingface.co/onnx-community/Qwen2.5-0.5B-Instruct) with [ONNX Runtime Mobile](https://onnxruntime.ai/docs/tutorials/mobile/) | Confirm graph operators, tokenizer, cache tensors and generation loop. A generic ONNX export may require a dedicated decoder or a different GenAI bundle. |
| GGUF text | A compatible small quantization through [llama.cpp for Android](https://github.com/ggml-org/llama.cpp/blob/master/docs/android.md) | Identify supported architecture, tokenizer, chat template, quantization and memory cost. Benchmark against the first two providers. |
| Speech and vision | Existing Xybrid speech adapter, Android system providers where available, task-specific ONNX or LiteRT graphs | Test actual audio, frame or tensor contracts. Track SDK-managed assets through their own inventory APIs and avoid redundant downloads. |

The API should accept a request to inspect any bundle and explain incompatibility precisely. A new tokenizer, unsupported operator, raw training checkpoint or hardware-specific compiled model can require conversion or an additional runtime. The plan does not promise arbitrary weights will run on arbitrary phones.

**First launch.** Detect ABI, Android version, SoC, free space, memory and accelerator availability. Choose a reviewed small starter and show the planned byte count through the test client. Start automatically when download policy and storage permit. Expose waiting, progress, retry and failure reasons. Defer large optional packs. Resume after restart through the same owner using [Android background work](https://developer.android.com/develop/background-work/background-tasks/persistent/how-to/long-running) within platform restrictions.

**Install.** Resolve a versioned manifest containing model family, capability, file roles, hashes, byte sizes, tokenizer and processor, context bounds, dtype, tensor layout and compatible runtime versions. Coalesce downloads by digest. Stage privately. Validate HTTP range offsets and validators on resume. Restart safely if the server sends the full file or the source changed. Check space for temporary and final files. Verify every artifact before atomic publication. An incomplete bundle remains unavailable. Support user-selected local imports through the same checks.

**Swap.** Register executable plugins at build time. Discover compatible model versions as data. Load a candidate in an isolated session, run a known-answer check, then change the default binding atomically. Pin each admitted attempt to its resolved version. Preserve old leases until completion. Drain before unloading or removing a provider. If two models cannot coexist, drain first and restore the previous verified version on failure. An explicit model choice must fail visibly if unavailable. Never silently choose a different model for a pinned request.

## Typed execution

The following names illustrate the proposed contract. Existing capability interfaces should migrate incrementally. Consumers should never choose native libraries or open model paths directly.

```kotlin
interface Operation<I : Any, O : Any> {
    val schema: String
}
interface MeshClient {
    suspend fun <I : Any, O : Any> submit(
        operation: Operation<I, O>,
        input: I,
        options: RequestOptions
    ): Admission<O>
}
interface JobHandle<O : Any> {
    val id: JobId
    fun events(after: Long): Flow<JobEvent>
    suspend fun await(): Outcome<O>
    suspend fun cancel()
}
```

| Operation | Input | Final result | Incremental data |
| --- | --- | --- | --- |
| Generate text | Prompt, context limit, optional structured schema | Text or a validated command proposal | Ordered tokens |
| Transcribe | Scoped audio handle, format, language | Timestamped transcript | Partial hypotheses |
| Synthesize | Text, voice and sampling parameters | Audio reference and duration | PCM blocks |
| Detect scenes | Timestamped frame references | Scene intervals and metadata | Bounded frame observations |
| Animate portrait | Portrait, audio and timing | Video reference and synchronization report | Progress or preview frames |

### Queue and recovery

- A request carries a caller-scoped idempotency key, schema version, input digests, deadline, priority, persistence class, allowed execution locations and optional model pin. The same key and payload returns the existing job. Conflicting reuse fails.
- Bound pending work by count and bytes per caller and globally. Reject oversized requests. A full queue suspends an eligible producer or returns a typed overload response. Keep control capacity for completion and cancellation. Admission into the queue never reserves accelerator memory.
- Journal durable jobs and committed outputs. A normal path is **accepted → waiting for inputs → ready → reserved → running → completed**. Failure, cancellation and expiration are explicit outcomes. On restart, reconcile interrupted attempts before retry. Use bounded retries for transient failures. Never duplicate completed side effects.
- Observers need independent replay cursors. A competing-consumer channel cannot supply a durable event history. Keep live tokens and media packets bounded. Detaching a client releases its subscription. Durable work survives client death. A session with no remaining owner stops.
- Cancellation requests native stop. Retain memory and device reservations until completion, stop acknowledgement or verified worker death. Discard late output from retired attempts.

### Dependencies and live streams

A finite directed acyclic graph expresses data dependencies. A single request and a ready graph node enter the same scheduler.

```mermaid
flowchart LR
    Clip --> Audio
    Clip --> Frames
    Audio --> Transcript
    Frames --> Scenes
    Transcript --> Context
    Scenes --> Context
    Context --> Proposal
    Proposal --> Validation
```

Validate schemas, shape, permissions, graph size and cycles before starting. A node becomes ready only when required inputs are committed. Specify accepted outcomes for optional branches. Failure blocks dependent nodes and releases unused references. Retain shared buffers until the last consumer finishes. Checkpoint committed artifacts rather than engine memory. A recovered job must still satisfy the original privacy policy.

For microphones, cameras and live conversations use timestamped, bounded streams. Define deadlines, clock alignment, allowed jitter and loss per port. Drop superseded preview frames with counters. Preserve ordered tokens and audio or explicitly interrupt the session. Test slow consumers, cancellation during fan-out, missing inputs and mismatched timestamps. See [MediaPipe synchronization](https://developers.google.com/edge/mediapipe/framework/framework_concepts/synchronization) and [AgentFlow graph design](https://github.com/ZenWayne/ZenAgent).

### Scheduling and resource arbitration

Begin with one heavy inference operation at a time. Establish a repeatable baseline before enabling additional concurrency. Thread limits alone cannot protect memory held by suspended native work.

1. **Filter.** Apply policy, task compatibility, verified revision, runtime capability, hardware, deadline and memory constraints to every route. Recheck on manual choice, retry, fallback and peer handoff.
2. **Rank.** Compare estimated queue wait, cold load, transfer, execution and output costs. Use deadline slack and the remaining graph path to prioritize urgent work. Age background jobs and cap consecutive work per caller. Prefer warm weights when this improves completion time.
3. **Reserve.** Atomically acquire incremental weight memory, session KV cache, scratch space, buffers, CPU permits and accelerator slots. Count shared resident weights once. Check both process budget and device headroom without subtracting resident allocations twice. No partial holds while waiting for other resources.
4. **Adapt.** Trim idle unleased weights first. Reduce concurrency under thermal or memory pressure. Require sustained recovery before raising it. Change quality or context only within the caller’s allowed range. Defer or fail when the request cannot fit.
5. **Measure.** Cache profiles by device, OS, driver, runtime, model digest and workload shape. Permit a pair of models to overlap only after measuring the pair. Enable preemption or batching only where the runtime exposes a safe boundary.

Use [Band](https://github.com/mrsnu/band) for scheduling experiments, [Triton’s rate limiter](https://github.com/triton-inference-server/server/blob/main/docs/user_guide/rate_limiter.md) for resource accounting and [MLC](https://github.com/mlc-ai/mlc-llm/blob/main/cpp/serve/engine.cc) for prefill and decode scheduling. These are design references. Keep the Android host as the sole admission authority.

## Eight service integrations

Expose capabilities to consumers. Keep a provider’s identity in the receipt. Passing a local substitute’s test proves that capability only. It cannot certify the named external service.

| Integration | Role and phone path | Evidence required |
| --- | --- | --- |
| Voicebox | Optional speech endpoint. Prefer a qualified local TTS and ASR provider. | Synthesize a new sentence, play it and recover its distinctive words from the audio. Test the Voicebox endpoint separately when available. |
| Open Notebook | Consumer of local text and embedding jobs. Local notebook storage, indexing, search and citations require their own implementation. | Add a unique source, restart offline, query a fact and return the matching source span. |
| ComfyUI | Optional workflow provider. Translate only explicitly supported graph operations into local image or video tasks. | A fresh prompt and seed yield a decodable result. Unsupported nodes are identified before execution. |
| AIRI | Conversation client consuming local generation and voice. Preserve explicit session context. | Refer to an earlier turn, cancel the next one and verify isolation between sessions. |
| Xybrid | In-process speech provider with SDK-managed assets. Route loads, work and release through the same admission policy. | Cold load and run both speech directions, release memory and reopen offline in the installed package. |
| Sophon Realtime | Optional live provider. A local conversation combines streaming ASR, generation and TTS. | Interrupt playback mid-turn. Measure stop latency and ensure no stale tokens or audio cross into the next turn. |
| LocAvatar | Live avatar protocol and an independent offline talking-head capability. | Use a fresh portrait and voice, inspect motion and measure audio alignment. Verify live media separately from negotiation. |
| StreamingSwap | Live frame transform, enabled only with an actual compatible engine and weights. | Measure the intended transformation, continuity, frame loss and latency. A relay, echo or socket handshake fails. |

No service is presumed to be running on the laptop. If an external endpoint is absent, report it unavailable and test the local capability under its own name.

## When the phone may use the Mac

Execution defaults to device-only. Model downloads have their own network policy. A permitted download gives no permission to transmit user data. The paired 128 GB Mac is an optional provider for a specific stage when measured local constraints or missing hardware prevent execution.

Before a transfer, record the unmet constraint, permitted peer, exact stage, data categories and output contract. Send only the necessary input handles through an authenticated channel. Keep local-only ancestors private, including their derived data unless explicitly permitted. Validate the returned digest, model identity and attempt before applying the result once. Propagate cancellation. A timeout or failed pairing never authorizes a public cloud fallback. A missing download, invalid input or crashed adapter should report the original problem.

## Seven implementation gates

Run each gate on **both physical devices** using the application package a user opens. Use test-owned media and a separate instrumented client. Keep the application installed. Do not pre-seed its private storage, use canned model output or count an emulator as a phone pass. Record each device as passed, failed, blocked or untested independently.

| Gate | Deliverable | Required device proof |
| --- | --- | --- |
| 1. Establish the sole execution owner | Clean standalone build, upstream component comparison, typed request and one bounded scheduler. Remove direct model calls on the migrated path. | Trace a fresh request from the installed client to the chosen host. Saturate the queue. Observe explicit overload, responsive cancellation and no duplicate execution on retry. |
| 2. Provision on startup | Catalog, verified installer, storage checks, progress and restart recovery. | Start without weights. Interrupt a download, restart and verify the completed digest. Test an invalid partial file, insufficient storage and a changed source. No broken bundle becomes active. |
| 3. Run offline | Qualify the LiteRT-LM and ONNX text paths. Record GGUF conformance separately. | Disconnect the Mac and network. Cold-start each provider with a different unseen prompt. Check a random input-dependent answer, receipt, model digest and actual backend. |
| 4. Switch models | Per-request pins, warm residency, isolated sessions, removal and rollback. | Run A → B → A in one process. Switch during an active request, cancel another and reject a corrupt update. Verify the old lease drains and a fresh session cannot see prior context. |
| 5. Execute a dependent media workflow | Typed graph, durable artifacts and revision-safe completion. | Join transcription and scene evidence from a fresh clip, produce a proposed beat change and render accepted media. Test a failed parent, undo plus divergent edit, restart, stale completion and preview/export parity. |
| 6. Qualify integrations and concurrency | Run the eight cases above. Add a concurrent interactive request during media work. | Report local and named-provider results separately. Compare scheduling policies under load, thermal pressure, cancellation and process death. Record blocked integrations explicitly. |
| 7. Prove optional offload | One explicitly allowed stage on the paired Mac, with provenance. | Repeat the local baseline with the Mac absent. Deny a pinned remote provider on a private job. Permit one oversized stage, interrupt the connection and verify scoped transfer, recovery and one result. |

### Evidence to keep

For each run record build ID, device and OS, model and adapter revisions, requested and actual backend, placement reason, queue wait, cold load, first token or frame, total time, peak memory, thermal state, cancellation latency and validation outcome. Keep input and output digests with test-owned artifacts. Exclude private prompts, credentials and raw user media from routine logs.

Compare identical inputs and model versions under a single heavy queue, priority with aging and warm affinity, then profiled placement. Separate cold and warm runs. Publish sample counts and p50/p95 latency with throughput, missed deadlines, dropped frames, output quality and leaked resources. Keep the simplest policy that meets the measured workload. A speedup that changes output quality or breaks a privacy or lifecycle check fails review.
