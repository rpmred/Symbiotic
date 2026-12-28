# Symbiotic service validation

27 December 2026 · Pixel 11 Pro XL and Mac · isolated test app

## What the existing architecture did

The app already constructs one ServiceMeshRegistry and one SymbioticOrchestrator in SymbioticContainer. The registry stores adapters by ServiceKind. It holds endpoint configuration, health and routing policy. The orchestrator handles speech routing, dictation into a notebook, search readback and media transfer to an avatar. The project already had this design before testing began.

The Pixel used the same registry and orchestrator throughout HybridRoutingTest. It generated “There is a silver telescope in room 33” through Xybrid, switched to Voicebox, dictated the sentence into a new notebook, and searched for the source using a fresh unique tag. With the speech endpoint deliberately unavailable, Xybrid read the retrieved result. Restoring the endpoint sent the identical text to Voicebox. See artifacts/service-proof/hybrid.txt.

The unit suite also changed the endpoint and speech policy during an outstanding request. The first call kept its original endpoint and the next two used the newly selected destinations. A separate delayed probe test verified that a result from an old endpoint did not mark its replacement online.

## Boundary of that result

- The existing registry constructs its adapter map once with associateBy. There is one entry per ServiceKind. Config edits and selection between existing speech providers work. Runtime registration, removal and unloading of arbitrary adapters have no API here.
- The routing policy applies to speech. Selecting local speech does not enforce a network ban across other capabilities. A notebook search can still use a server. The hybrid check explicitly used a remote notebook.
- MeshViewModel previously called concrete adapters for many operations. Lookup for knowledge, media graphs, realtime sessions, avatar controls and voice listing now uses the existing registry. Xybrid download and memory management remain SDK-specific. No new service plane, persistent deployment, or screen was added.
- The phone used USB forwarding to test-only loopback services. This run does not establish Wi-Fi provisioning, automatic laptop discovery, background service startup, GPU availability or sustained production load.

## Fresh inputs and measured results

| Service | Execution path | Evidence and limits |
|---|---|---|
| Voicebox | Mac CPU, Kokoro and Whisper Base | Ticket 730 and the full sentence matched. Audio came from synthesis. Live microphone dictation was not exercised. |
| Open Notebook | Mac API, source worker, disposable SurrealDB | Created a unique notebook and text source. Search recovered the jade harbor gate. The hybrid check also exercised dictation and readback. Semantic embeddings and podcast generation were outside the run. |
| ComfyUI | Mac CPU, Stable Diffusion 1.5 | Two distinct generated 384 × 384 images, then a 24-frame H.264 dissolve. The Pixel decoded the two-second MP4 and verified different end frames. This does not establish a native video diffusion model. |
| AIRI | Server runtime and SDK with a local Qwen companion peer | A fresh question about rain got a generated umbrella recommendation through the bus. This used a dedicated test companion. |
| Xybrid | Pixel, Phonon 31M and Whisper Tiny cached on device | Speech and transcription ran in device-only mode. Code 749 was correct. “Cedar” became “Seater.” |
| Sophon Realtime | Official gateway, alternate speech engine | The Pixel sent 215,040 PCM bytes about pier 17 and received 230,400 bytes of spoken advice. The engine used Whisper, Qwen and Kokoro. The native Sophon weights were not run. |
| LocAvatar | Android WebRTC and an aiortc test peer | The peer accepted a synthetic PNG. The phone set the remote SDP answer. No talking head, lip sync, microphone or decoded avatar video was verified. |
| StreamingSwap | Custom JPEG worker with Pillow inversion | 12 random tiles matched the expected inversion. The phone sampled and checked 11 frames from the generated clip. The Mac checked all 24. This verified a filter. Identity transfer remains untested. The inspected StreamingSwap commit dd2c731 contained only a README. |

The Mac session could not initialize Metal. The tests used CPU models and explicitly identified substitutes. A result from a substitute proves only the listed path.

## Reproduction details

The Android Gradle property symbioticProof=true gives debug builds a separate ai.symbiotic.app.proof package. Tests are opt-in. Use disposable data because ingestion and generation create real records and files. Successful checks write evidence to the test app's internal files directory. Preserve that evidence before removing the package.

| Android class | Instrumentation arguments | Checks |
|---|---|---:|
| OfflineSpeechTest | asrId=whisper-tiny-ggml, ttsId=phonon-31m-en, download=true for first setup only | 2 |
| LiveServicesTest | live=true, checkpoint=v1-5-pruned-emaonly.safetensors | 5 |
| StreamingServicesTest | fixtures=true, video=true after LiveServicesTest | 4 |
| HybridRoutingTest | hybrid=true after speech model setup | 1 |

The host tests use the frontier module's opt-in symbioticHostProof=true Gradle property. LiveBridgeTest runs four additional checks using the existing registry and orchestrator. It requires FFmpeg and the saved lighthouse.mp4. The standard unit suite uses no live services.

| Phone port | Mac port | Dependency used |
|---|---|---|
| 17493 | 17493 | Voicebox 3448b18 with kokoro:af_heart and Whisper Base |
| 5055 | 5055 | Open Notebook bb84f9b, database and source worker |
| 8188 | 8188 | ComfyUI 3640a9f with the SD 1.5 checkpoint |
| 6121 | 16121 | tools/service-proof/airi-peer.mjs, PORT=16121, @proj-airi/server-runtime and server-sdk 0.17.1 |
| 8780 | 18780 | Sophon a236102 gateway, v1 engine and bridge on 18571, gateway ASR disabled |
| 8894 | 18894 | tools/service-proof/fixtures.py, AVATAR_PORT=18894 and ENGINE_PORT=18571 |
| 8900 | 18900 | tools/video-worker/worker.py, port 18900, invert effect |

The loopback fixtures use aiohttp, aiortc and NumPy. Both conversational tests use a CPU llama-server on 18575 with Qwen2.5 0.5B Instruct Q5_K_M. The private test endpoints provide no shared deployment or authentication. Keep them on loopback. The app does not bundle model weights.

## Verification

The integrated main checkout passed 27 JVM unit tests. The working tree passed 4 opt-in host integration checks and 12 isolated Pixel checks. The merged checkout built debug, instrumentation and release APKs. Android app lint reported zero errors and six warnings. The Pixel ran the working tree's isolated test variant. Its ordinary app and data were left intact. The original checkout and integrated main differ in a pre-existing UI test guard, outside these service checks.

## Build options after integration

The ordinary app uses the host to route inference and keeps the device-only speech default. Set `-PsymbioticProof=true` to build the separate debug package. The live bridge tests require the local services above. Compile them without contacting services using `./gradlew -PsymbioticHostProof=true :adapter:frontier:compileTestKotlin`.

The optional Cutchemist graph uses a separate pinned checkout. Run `./gradlew -PsymbioticCutchemist=true -PcutchemistDir=/path/to/checkout :app:compileDebugKotlin` to verify it. The default checkout is `~/cutchemist`. The two earlier design drafts are in [proposals](proposals/). The [current architecture](ARCHITECTURE.md) describes the integrated app.
