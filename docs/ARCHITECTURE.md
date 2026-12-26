# Symbiotic Unified Architecture

Symbiotic merges two layers into one minimal, rock-solid Android-first core:
1. **The 8-Service Local AI Mesh** (`Voicebox`, `Open Notebook`, `ComfyUI`, `AIRI`, `Xybrid`, `Sophon-Realtime`, `LocAvatar`, `StreamingSwap`) via 6 capability contracts and zero-modification adapters.
2. **The One-Writer Beat Editor & Single-Composition Media3 Engine** (`WeftCut` one-writer + snapshots + roles, `FableCut` sheets + revision-checked patch commands + gesture table, `Scarlet` per-change Before/After Keep/Revise/Reject, and Media3 `1.12.0-rc02` `CompositionPlayer` + `Transformer`).

---

## 1. Architectural Decision & Empirical Media3 Verdict (Pixel 11 Pro XL · Android 17)

**Decision: Support full Beat Cutaways + PiP B-roll + Music Bed in ONE Media3 `Composition` (`CompositionPlayer` + `Transformer`) with ZERO ExoPlayer fallback, while keeping role-based phone UX (no track headers, 100% clip width).**

Why we rejected BOTH the artificial 1-sequence ban AND the ExoPlayer preview fallback after reading Media3 `1.12.0-rc02` source code and running the live hardware spike (`Media3RenderSpikeTest`) on **Pixel 11 Pro XL (Android 17, API 37)**:

| Claim / Unknown | Source Code + Hardware Finding (Media3 `1.12.0-rc02` on Pixel 11 Pro XL) | Architecture Decision |
|---|---|---|
| Multiple audio sequences (Voice + Music Bed) | `DefaultAudioMixer` mixes multiple audio sequences natively in both `CompositionPlayer` and `Transformer`. Verified with 4-beat voice + `GainAudioProcessor` music bed in `fourBeatCutawayAndMusicBedPreviewMatchesExport` (PASS). | **Supported natively** — zero fallback. |
| Multiple video sequences (PiP B-roll over Anchor) | `MultipleInputVideoGraph.Factory()` + `SymbioticVideoCompositorSettings` (`inputId = 0` top PiP with `alpha = 0f` in gaps, `inputId = 1` primary video) renders identical blended pixels in `CompositionPlayer` and `Transformer`. Verified in `multiSequencePipAndMusicBedPreviewMatchesExportAndSurvivesPostEosReplay` (PASS). | **Supported natively** — zero fallback. |
| `DefaultVideoCompositor.isInputEnded` EOS bug | Confirmed still present in `1.12.0-rc02` (`DefaultVideoCompositor.java:158,194`). Once EOS fires, reusing the same compositor throws `IllegalStateException`. | Solved in 25 lines via `EndOfInputWatchingVideoGraphFactory` recycling `CompositionPlayer` inside `Media3PreviewEngine`. |
| Multi-video mid-stream `seekTo` stall | Observed empirically on Pixel 11 Pro XL: raw `CompositionPlayer.seekTo()` across 2-video sequence item boundaries stalled `MultipleInputVideoGraph`. | Solved cleanly in `Media3PreviewEngine.seekTo()` by reloading `CompositionPlayer` at `startPositionMs` when `requiresMultiInputVideoGraph == true`. Verified live seek + EOS replay (PASS). |
| ExoPlayer + Compose-overlay fallback | Creates a second renderer that diverges from `Transformer` export. Completely unnecessary because `CompositionPlayer` passes preview-vs-export RGB parity for single-video, multi-video PiP, and multi-audio music bed. | **Deleted / banned.** One `Composition` drives both preview and export. |
| Narrow phone width (360–412 dp) | Track header columns steal 12–31% of screen width. | **Role-based UI (`Anchor`, `B-roll`, `PiP`, `Overlays`, `Music`, `Captions`)** + full-width Clipper sheet with zero track headers. |

---

## 2. Unified End-to-End Data Flow

```mermaid
flowchart TB
    subgraph Inputs["3 Mutation Inputs -> 1 Writer"]
        UI["Screen Edits (:app)<br/>Script · Look Layers · Clipper Gestures"]
        LLM["LLM Command Batches<br/>Open Notebook · AIRI · Xybrid · Sophon"]
        JOBS["Finished Generation Jobs<br/>Voicebox (voice) · ComfyUI (B-roll/PiP) · LocAvatar (anchor)"]
    end

    subgraph Domain["Pure JVM Core Domain (:core:domain · zero Android/Media3 imports)"]
        STORE["ProjectStore (One Writer)<br/>Revision Check · Atomic Batches · Snapshots · Undo/Redo · Command Log"]
        REVIEW["Scarlet PendingChangeBatch<br/>Before / After · Keep / Revise / Reject"]
        COMPILE["CompositionCompiler.compile()<br/>Pure CompositionSpec (Primary Video · Optional PiP · Voice · Optional MusicBed)"]
    end

    subgraph Engine["Isolated Render Engine (:engine:media3 · Media3 1.12.0-rc02)"]
        BUILD["Media3CompositionBuilder<br/>ONE Media3 Composition"]
        PREV["Media3PreviewEngine (PreviewEngine)<br/>CompositionPlayer + MultipleInputVideoGraph + EOS/Seek Recycle"]
        EXP["Media3ExportEngine<br/>Transformer -> H.264 / AAC MP4"]
    end

    UI --> STORE
    LLM --> REVIEW
    REVIEW -->|"Keep (1 undo step)"| STORE
    JOBS --> STORE
    STORE --> COMPILE
    COMPILE --> BUILD
    BUILD --> PREV
    BUILD --> EXP
```

---

## 3. Complete 8-Project Upstream Protocol & Role Matrix

| Rollout Phase | Project | Default Port & Transport | Core Upstream Endpoints | Role in Symbiotic `ProjectStore` | Upstream Changes Needed |
|---|---|---|---|---|---|
| **Phase 1: Core Triad** | **Voicebox** (`jamiepine/voicebox`) | `:17493` HTTP + Multipart + SSE | `GET /health`, `GET /.well-known/voicebox`, `GET /v1/audio/voices`, `POST /v1/audio/speech`, `POST /v1/audio/transcriptions`, `GET /events/speak` | Produces beat `voice: MediaRef` (`SetBeatVoice`) and transcribes dictation | **None** |
| **Phase 1: Core Triad** | **Open Notebook** (`lfnovo/open-notebook`) | `:5055` HTTP + SSE + Bearer | `GET /health`, `GET /api/config`, `GET /api/capabilities`, `/api/notebooks`, `/api/sources`, `/api/search`, `/api/chat`, `/api/podcasts` | Research knowledge store + LLM command batch generator (`PendingChangeBatch`) | **None** |
| **Phase 1: Core Triad** | **ComfyUI** (`Comfy-Org/ComfyUI`) | `:8188` HTTP + WebSocket | `GET /system_stats`, `GET /queue`, `POST /prompt`, `GET /history/{id}`, `POST /upload/image`, `GET /view`, `POST /interrupt`, `WS /ws` | Generates beat `cutaways`, `pipClips`, and anchor backdrops (`AddCutaway` / `AddPipClip`) | **None** |
| **Phase 2: Phone Interface** | **AIRI** (`moeru-ai/airi`) | `:6121` WebSocket | `WS /ws` (`@proj-airi/server-shared` Eventa + SuperJSON) | Live companion voice/text event bus | **None** |
| **Phase 2: Phone Interface** | **Xybrid** (`xybrid-ai/xybrid`) | In-process Rust + ONNX FFI (`ai.xybrid:xybrid-kotlin:0.23.0`) | `Xybrid.init()`, `extractedModelIdsAsync()`, `Xybrid.model(id).load().run()` | Offline on-device TTS/ASR/LLM when host is unreachable | **None** |
| **Phase 3: Frontier** | **Sophon-Realtime** (`adventists-ai/sophon-realtime`) | `:8780` Live Gateway WS | `GET /health`, `WS /v1/realtime`, `WS /v1/live/sessions`, `WS /v1/live/frames` | Interruptible full-duplex voice (`mac_v2` MLX ~23 GB or CUDA) | **None** |
| **Phase 3: Frontier** | **LocAvatar** (`locraftapp/locavatar`) | `:8894` HTTP + WebRTC (`aiortc`) | `GET /api/avatar-live/status`, `POST /api/avatar-live/offer`, `/portrait`, `/engine`, `/voice` | Generates lip-synced `anchor: MediaRef` / live video avatar (`SetBeatAnchor`) | **None** |
| **Phase 3: Frontier** | **StreamingSwap** (`aim-uofa/StreamingSwap`) | Research / pending code release | Honest `ResearchPending` until weights/inference code ship; custom worker `/health` probe ready | Future `VideoFrameTransformCapability` worker on RTX 4090 | Thin worker wrapper once released |

---

## 4. Gradle Module Architecture & Clean Boundaries

| Layer | Module | Dependencies & Boundary Rules |
|---|---|---|
| Pure Domain | `:core:domain` | Pure Kotlin JVM (21), `kotlinx-serialization` 1.13, `kotlinx-coroutines` 1.11. **Zero Android or Media3 imports.** Holds `Project`, `Beat`, `ProjectCommand`, `ProjectStore`, `PendingChangeBatch`, `CompositionCompiler`. |
| Core Contracts | `:core:contracts` | Pure Kotlin JVM (21). 6 capability interfaces (`SpeechSynthesis`, `SpeechRecognition`, `Knowledge`, `MediaGraph`, `RealtimeDuplex`, `VideoAvatar` + `VideoFrameTransform`). |
| Core Transport | `:core:transport` | Pure Kotlin JVM (21). Ktor 3.6.3 + OkHttp 5.5.1 (HTTP/2, Multipart, SSE, WebSockets). |
| Core Registry | `:core:registry` | Pure Kotlin JVM (21). Multi-host node configs, live health prober, routing policy, cross-service pipelines (`SymbioticOrchestrator`). |
| Render Engine | `:engine:media3` | Android library (API `37.2`, `minSdk 29`). Pins Media3 `1.12.0-rc02`. Exposes `PreviewEngine` & `Media3ExportEngine` so Media3 `@ExperimentalApi` stays isolated in one module. |
| Service Adapters | `:adapter:voicebox`, `:adapter:opennotebook`, `:adapter:comfyui`, `:adapter:airi`, `:adapter:xybrid`, `:adapter:frontier` | Thin wire adapters + Ktor MockEngine unit test suites + real `ai.xybrid:xybrid-kotlin:0.23.0` native ARM64 AAR. |
| Android App | `:app` | AGP `9.5.3` (built-in Kotlin), Gradle `9.9.4`, Kotlin `2.5.0`, API `37.2`, Compose BOM `2026.12.00`, Navigation 3 `1.2.2`, DataStore `1.3.0`. |

---

## 5. Build Phases & Exit Tests

1. **Phase 1 — Media3 Render Spike (PASSED on Pixel 11 Pro XL · Android 17)**: `Media3RenderSpikeTest` verifies 4-beat cutaways + Voice + Music Bed AND 2-video PiP + Voice + Music Bed have RGB pixel parity between `CompositionPlayer` and `Transformer`, live multi-video seek works without stalling, and post-EOS replay works without crashing.
2. **Phase 2 — One-Writer Document & Store (IMPLEMENTED & UNIT-TESTED)**: `ProjectStoreAndCompilerTest` verifies revision rejection, whole-batch atomicity, command-log deterministic replay, undo/redo, and Scarlet `PendingChangeBatch` atomic keep/undo.
3. **Phase 3 — Look Surface without Tracks**: Beat rundown strip, role-based layer list (`Anchor`, `B-roll`, `PiP`, `Overlays`, `Music`, `Captions`), same-height sheets so preview never moves, contextual bottom action bar.
4. **Phase 4 — Full-Width Clipper**: Fixed center playhead, trim grips with haptic ticks, touch gesture constants (9 px slop, 430 ms long press, 320 ms double tap, 46 px edge auto-scroll).
5. **Phase 5 — Live AI Change Review + Core Triad Generation**: Open Notebook / Voicebox / ComfyUI / LocAvatar jobs dispatch directly to `ProjectStore` and `PendingChangeBatch` (Before / After / Keep / Revise / Reject).
