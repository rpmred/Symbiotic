# Symbiotic Unified Architecture

Symbiotic is an Android-first, multi-host local AI orchestration client and core protocol layer designed so **Voicebox**, **Open Notebook**, **ComfyUI**, **AIRI**, **Xybrid**, **Sophon-Realtime**, **LocAvatar**, and **StreamingSwap** work together through one clean core layer with **minimal-to-zero upstream modifications**—while allowing deep custom pipelines where needed.

---

## 1. Architectural Thesis: Why One Core Layer Makes All 8 Projects Composable

Every project in this ecosystem exposes a clean, self-contained local interface, yet each speaks a slightly different transport and schema (OpenAI-compat REST, FastAPI + SurrealDB REST, ComfyUI Graph + WebSocket, Eventa + SuperJSON WebSocket, Rust/ONNX in-process FFI, OpenAI Realtime / GPT-Live WebSocket, WebRTC SDP + HTTP control).

Rather than writing $O(N^2)$ pairwise glue or forking 8 upstream repos, Symbiotic defines **one thin, strongly-typed Core Layer** composed of:

1. **6 Orthogonal Capability Contracts (`:core:contracts`)** — pure Kotlin/JVM interfaces decoupled from Android UI and vendor wire formats.
2. **4 Transport Primitives (`:core:transport`)** — unified Ktor 3 + OkHttp 5 HTTP/Multipart, Server-Sent Events (SSE), WebSocket (JSON + binary frames), and WebRTC signaling/local FFI bridges.
3. **1 Persisted Mesh Registry, Live Prober & Policy Router (`:core:registry`)** — tracks every node's real URL (Tailscale MagicDNS, LAN IP, or `127.0.0.1` via `adb reverse`), optional auth token, measured health/latency/accelerator state, and routes capability calls across hosts or on-device fallback.
4. **Thin Per-Project Adapters (`:adapter:*`)** — isolate each project's exact upstream wire protocol so **zero upstream patches are required** for the first 7 projects.

```mermaid
flowchart TB
    subgraph Phone["Android Phone (Pixel / Android 17 · API 37 · Jetpack Compose + Navigation 3)"]
        UI["Symbiotic UI (:app)<br/>Mesh Hub · Triad Workspaces · Phone & Frontier Controls"]
        Store["DataStore Preferences<br/>Persisted Node URLs, Tokens & Policies"]
        Audio["Native Android Hardware I/O<br/>AudioRecord · AudioTrack · Camera · WebRTC"]
        Registry["Core Mesh Registry & Orchestrator (:core:registry)<br/>Live Prober · Capability Router · Cross-Service Pipelines"]
        Contracts["6 Core Capability Contracts (:core:contracts)<br/>SpeechSynth · SpeechRec · Knowledge · MediaGraph · RealtimeDuplex · VideoAvatar"]
        Transport["Unified Transport (:core:transport)<br/>Ktor 3 + OkHttp 5 (HTTP · Multipart · SSE · WS)"]
        Xybrid["On-Device Adapter (:adapter:xybrid)<br/>Xybrid Rust + ONNX Runtime FFI (Offline)"]
    end

    subgraph Phase1["Phase 1 — Core Triad (Mac / Linux / GPU Host)"]
        VB["Voicebox (:17493)<br/>/v1/audio/speech · /v1/audio/transcriptions · /profiles · /events/speak"]
        ON["Open Notebook (:5055)<br/>/api/notebooks · /api/sources · /api/search · /api/chat · /api/podcasts"]
        CUI["ComfyUI (:8188)<br/>/prompt · /queue · /history · /view · /system_stats · WS /ws"]
    end

    subgraph Phase2["Phase 2 — Companion Bus"]
        AIRI["AIRI server-runtime (:6121)<br/>WS /ws (Eventa + SuperJSON)"]
    end

    subgraph Phase3["Phase 3 — Frontier Experiments (Matched Hardware)"]
        SOPHON["Sophon-Realtime (:8780)<br/>WS /v1/realtime · /v1/live/sessions · /v1/live/frames"]
        LOC["LocAvatar (:8894)<br/>/api/avatar-live/status · /offer (WebRTC) · /portrait · /voice"]
        SWAP["StreamingSwap (Pending Release)<br/>VideoFrameTransform Worker Contract"]
    end

    UI --> Registry
    Store --> Registry
    UI --> Audio
    Registry --> Contracts
    Contracts --> Transport
    Contracts --> Xybrid

    Transport -->|":adapter:voicebox"| VB
    Transport -->|":adapter:opennotebook"| ON
    Transport -->|":adapter:comfyui"| CUI
    Transport -->|":adapter:airi"| AIRI
    Transport -->|":adapter:frontier"| SOPHON
    Transport -->|":adapter:frontier"| LOC
    Transport -.->|":adapter:frontier (pending code)"| SWAP
```

---

## 2. Complete Upstream Protocol & Integration Matrix

| Rollout Phase | Project | Default Port & Transport | Health / Discovery Probes | Core Upstream Endpoints | Upstream Changes Needed |
|---|---|---|---|---|---|
| **Phase 1: Core Triad** | **Voicebox** (`jamiepine/voicebox`) | `:17493` HTTP + Multipart + SSE | `GET /health`, `GET /.well-known/voicebox`, `GET /engines` | `GET /v1/audio/voices`, `GET /profiles`, `POST /v1/audio/speech`, `POST /v1/audio/transcriptions`, `POST /speak`, `GET /events/speak` | **None** (enable LAN/Tailscale host allowance for Voicebox 0.7 DNS-rebinding guard when non-loopback) |
| **Phase 1: Core Triad** | **Open Notebook** (`lfnovo/open-notebook`) | `:5055` HTTP + SSE + Bearer | `GET /health`, `GET /api/config`, `GET /api/capabilities`, `GET /api/auth/status` | `GET/POST /api/notebooks`, `GET/POST /api/sources`, `POST /api/search`, `POST /api/chat`, `GET/POST /api/podcasts`, `GET /api/commands` | **None** (OpenAI-compatible TTS/STT provider config can point straight at Voicebox `:17493/v1`) |
| **Phase 1: Core Triad** | **ComfyUI** (`Comfy-Org/ComfyUI`) | `:8188` HTTP + WebSocket | `GET /system_stats`, `GET /features`, `GET /queue` | `POST /prompt`, `GET /history/{prompt_id}`, `GET /api/jobs`, `POST /api/jobs/{id}/cancel`, `POST /upload/image`, `GET /view`, `POST /interrupt`, `WS /ws?clientId={uuid}` | **None** |
| **Phase 2: Phone Interface** | **AIRI** (`moeru-ai/airi`) | `:6121` WebSocket | TCP/WS handshake to `/ws` (`@proj-airi/server-shared` event bus) | Eventa + SuperJSON frames: `input:text`, `output:gen-ai:chat:*`, `modules:channel-server` presence | **None** (Symbiotic phone acts as a native Kotlin peer on the AIRI bus) |
| **Phase 2: Phone Interface** | **Xybrid** (`xybrid-ai/xybrid`) | In-process native Rust FFI (`ai.xybrid:xybrid-kotlin`, `minSdk 29`) | Runtime init + local cached model registry check | `Xybrid.init(context)` -> `Xybrid.model(id).load()` -> `model.runAsync(Envelope)` (TTS/ASR/LLM/embeddings) | **None** (embedded via `:adapter:xybrid` AAR; offline capability provider) |
| **Phase 3: Frontier** | **Sophon-Realtime** (`adventists-ai/sophon-realtime`) | `:8780` Live Gateway WS / `:8000` Engine | `GET /health` on `:8780` | `WS /v1/realtime` (OpenAI Realtime), `WS /v1/live/sessions` (GPT-Live), `WS /v1/live/frames` (camera), `POST /v1/chat/completions` | **None** |
| **Phase 3: Frontier** | **LocAvatar** (`locraftapp/locavatar`) | `:8894` HTTP + WebRTC (`aiortc`) + SSE | `GET /api/avatar-live/status` | `POST /api/avatar-live/offer` (WebRTC SDP), `GET /api/avatar-live/stream`, `POST /api/avatar-live/portrait`, `POST /api/avatar-live/engine`, `POST /api/avatar-live/voice`, `POST /api/avatar-live/voice/clone` | **None** |
| **Phase 3: Frontier** | **StreamingSwap** (`aim-uofa/StreamingSwap`) | Research / pending public inference code | Honest `ResearchPending` status until weights & inference server exist | Pluggable `VideoFrameTransform` contract (`POST /transform/session`, binary WS/WebRTC frame loop) | **Thin Python/CUDA worker wrapper** once upstream releases weights & inference code |

---

## 3. The 6 Orthogonal Capability Contracts (`:core:contracts`)

1. **`SpeechSynthesisCapability`** — Implemented by **Voicebox** (remote studio/cloned voices) and **Xybrid** (on-device offline ONNX/Rust). Normalizes voice discovery (`listVoices()`) and audio synthesis (`synthesize(SynthesisRequest): AudioPayload`).
2. **`SpeechRecognitionCapability`** — Implemented by **Voicebox** (Whisper server via `/v1/audio/transcriptions`) and **Xybrid** (on-device ASR). Normalizes WAV/audio upload -> `Transcript(text, language, segments)`.
3. **`KnowledgeCapability`** — Implemented by **Open Notebook**. Normalizes notebook listing/creation, source ingestion (text/transcript/URL), hybrid semantic/full-text search, and research chat.
4. **`MediaGraphCapability`** — Implemented by **ComfyUI**. Normalizes node-graph prompt submission (`submitWorkflow`), live WebSocket execution stream (`observeExecution`), queue/system stats inspection, asset upload/fetch, and cancellation/interrupt.
5. **`RealtimeDuplexCapability`** — Implemented by **Sophon-Realtime** and **AIRI**. Normalizes bidirectional low-latency sessions (`connectSession`), barge-in interruption, text/audio event streams, and optional camera frame injection.
6. **`VideoAvatarCapability`** — Implemented by **LocAvatar** (WebRTC SDP offer/answer + portrait/engine/voice control) and defines the `VideoFrameTransformCapability` extension point for **StreamingSwap**.

---

## 4. Zero-Modification Cross-Service Orchestration Pipelines

Because every adapter converts its native response into canonical `:core:contracts` artifacts (`AudioPayload`, `Transcript`, `NotebookSummary`, `MediaArtifactRef`), `:core:registry`'s `SymbioticOrchestrator` composes them on the phone without patching any server:

1. **Dictate-to-Notebook (`Voicebox -> Open Notebook`)**: Record mic audio on Android -> transcribe via Voicebox (`POST /v1/audio/transcriptions`) or offline Xybrid -> ingest transcript directly as a source note into a selected Open Notebook (`POST /api/sources`).
2. **Research-to-Speech (`Open Notebook -> Voicebox`)**: Search or query an Open Notebook -> speak the answer through any Voicebox voice profile (`POST /v1/audio/speech`) -> play directly on Android `AudioTrack`.
3. **Notebook-to-Visual (`Open Notebook -> ComfyUI`)**: Take a research snippet/prompt from Open Notebook -> dispatch a ComfyUI workflow graph (`POST /prompt`) -> track live sampling steps over `WS /ws` -> render output from `GET /view`.
4. **Portrait-to-Avatar (`ComfyUI -> LocAvatar`)**: Fetch a rendered PNG from ComfyUI `GET /view` -> upload directly to LocAvatar `POST /api/avatar-live/portrait` -> establish WebRTC session via `POST /api/avatar-live/offer`.
5. **Online/Offline Continuity (`Host Nodes <-> Xybrid`)**: The `CapabilityRouter` selects the active host node when reachable and falls back to `Xybrid` on-device only when explicitly enabled and an actual model is cached locally.

---

## 5. Multi-Host Topology & Hardware Placement

Each service node stores its own independent `baseUrl` and optional `authToken` in Android **DataStore**. This allows mixing heterogeneous machines simultaneously over **Tailscale**, **LAN**, or **USB `adb reverse`**:

- **Apple Silicon 128 GB Unified Memory Mac** (e.g., `http://<tailscale-host>:<port>`): Runs **Voicebox** (MLX), **Open Notebook** (FastAPI + SurrealDB), **ComfyUI** (MPS), **AIRI**, **Sophon-Realtime v2** (`mac_v2` MLX, ~23 GB), and **LocAvatar** (`run-mlx-demo.sh`, 24 GB+ unified memory).
- **NVIDIA RTX 4090 / 5090 Workstation** (optional split host): Runs high-FPS **ComfyUI** (CUDA), **LocAvatar** (`vidu_live.py` CUDA/FP8, 25–40 fps), **Sophon-Realtime** (vLLM-Omni), and future **StreamingSwap** (~20 fps RTX 4090).
- **Android Phone (Pixel 11 Pro XL · Android 17)**: Runs the **Symbiotic** native Compose client, mic/speaker/camera I/O, WebRTC receiver, and **Xybrid** offline Rust/ONNX inference.

---

## 6. Gradle Module Graph & Bleeding-Edge Android Stack

| Layer | Module | Tech Stack |
|---|---|---|
| Core Contracts | `:core:contracts` | Pure Kotlin JVM (21), `kotlinx-serialization` 1.13, `kotlinx-coroutines` 1.11 |
| Core Transport | `:core:transport` | Ktor Client 3.6.3 (OkHttp 5.5.1 engine, ContentNegotiation, WebSockets, SSE) |
| Core Registry | `:core:registry` | Multi-node mesh state, concurrent health probing, capability router, cross-service orchestrator |
| Phase 1 Adapters | `:adapter:voicebox`, `:adapter:opennotebook`, `:adapter:comfyui` | Full live wire implementations + Ktor MockEngine unit test suites |
| Phase 2 Adapters | `:adapter:airi`, `:adapter:xybrid` | AIRI WebSocket event bus + real `ai.xybrid:xybrid-kotlin` Android AAR (`minSdk 29`) |
| Phase 3 Adapters | `:adapter:frontier` | Sophon-Realtime WS/Health, LocAvatar WebRTC signaling/control, honest StreamingSwap contract |
| Android App | `:app` | AGP 9.5.3 (built-in Kotlin), Gradle 9.9.4, `compileSdk = 37`, `targetSdk = 37`, `minSdk = 29`, Compose BOM `2026.12.00`, Material 3, Navigation 3 `1.2.2`, DataStore `1.3.0` |

---

## 7. Non-Negotiable Ground-Truth Invariants

- **Zero Fabricated Telemetry**: If a service is unreachable, unconfigured, or returns an HTTP error, the UI surfaces the exact status (`Unreachable`, HTTP status code, or error text) and never synthesizes fake latency, fake VRAM, fake voices, or fake success banners.
- **No Unbacked Controls**: Every saved endpoint, token, enabled toggle, voice selection, or routing policy persists via DataStore and drives real network/runtime calls.
- **Honest Frontier Status**: StreamingSwap explicitly displays `Research Pending (Upstream Code Unavailable)` until inference code and weights are published—never wired to a stubbed fake swapper.
