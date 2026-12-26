# Symbiotic

Unified local-first Android orchestration client and core protocol layer for **Voicebox**, **Open Notebook**, **ComfyUI**, **AIRI**, **Xybrid**, **Sophon-Realtime**, **LocAvatar**, and **StreamingSwap**.

See [docs/ARCHITECTURE.md](docs/ARCHITECTURE.md) for the complete architecture, protocol matrix, cross-service pipelines, and hardware matching guide.

## Stack

- Bootstrapped with Google's official `android create empty-activity` CLI
- Gradle `9.9.4` · AGP `9.5.3` (built-in Kotlin) · Kotlin `2.5.0` · JDK 21
- Android API `37.2` (`compileSdk = 37.2`, `targetSdk = 37`, `minSdk = 29`)
- Jetpack Compose BOM `2026.12.00` · Material 3 · Navigation 3 `1.2.2` · DataStore `1.3.0`
- Ktor Client `3.6.3` (OkHttp `5.5.1`, WebSockets, SSE, `kotlinx.serialization` `1.13.0`)
- Media3 `1.12.0-rc02` (`CompositionPlayer` + `Transformer` + `MultipleInputVideoGraph` + `DefaultAudioMixer`)
- Xybrid Rust + ONNX Runtime Android AAR (`ai.xybrid:xybrid-kotlin:0.23.0`)

## Modules

- `:core:contracts` — 6 orthogonal capability contracts + canonical data models
- `:core:domain` — Pure JVM beat document, One-Writer `ProjectStore`, Scarlet AI change review, and `CompositionCompiler`
- `:core:transport` — Ktor/OkHttp HTTP, Multipart, SSE, and WebSocket transport
- `:core:registry` — Multi-host service registry, live prober, routing policy, and cross-service orchestrator
- `:engine:media3` — Single-`Composition` `PreviewEngine` (`CompositionPlayer`) and `Media3ExportEngine` (`Transformer`) supporting cutaways, PiP, and music bed with zero ExoPlayer fallback
- `:adapter:voicebox`, `:adapter:opennotebook`, `:adapter:comfyui` — Phase 1 Core Triad adapters
- `:adapter:airi`, `:adapter:xybrid` — Phase 2 Phone Interface & on-device offline adapters
- `:adapter:frontier` — Phase 3 Sophon-Realtime, LocAvatar, and StreamingSwap adapters
- `:app` — Jetpack Compose Android application

## Quick Commands

```bash
# Run all JVM unit tests
./gradlew test :app:testDebugUnitTest

# Build and run on a connected Android device
./gradlew :app:assembleDebug
android run app/build/outputs/apk/debug/app-debug.apk

# Run end-to-end instrumented Compose UI and Media3 render spike tests on connected device
./gradlew :app:connectedDebugAndroidTest :engine:media3:connectedDebugAndroidTest

# Optional USB tunneling to local Mac services (Core Triad)
adb reverse tcp:17493 tcp:17493  # Voicebox
adb reverse tcp:5055 tcp:5055    # Open Notebook
adb reverse tcp:8188 tcp:8188    # ComfyUI
```
