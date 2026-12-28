<div align="center">
  <a href="https://rpmred.github.io/Symbiotic/">
    <img src="docs/assets/readme-hero.png" alt="Symbiotic — In the beginning was the Word. Then the Word was rented." width="100%">
  </a>
</div>

<div align="center">
  <img src="docs/assets/badges/24-gradle-modules.svg" alt="24 Gradle modules">
  <img src="docs/assets/badges/8-typed-operations.svg" alt="8 typed operations">
  <img src="docs/assets/badges/108-kotlin-files.svg" alt="108 Kotlin files">
  <img src="docs/assets/badges/174-tests.svg" alt="174 tests">
</div>

<div align="center">
  <img src="docs/assets/badges/0-cloud-required.svg" alt="0 cloud required">
  <img src="docs/assets/badges/witnessed-android-15-emulator.svg" alt="Witnessed on the Android 15 emulator">
  <img src="docs/assets/badges/untested-on-physical-phones.svg" alt="Untested on physical phones">
</div>

<p align="center"><sub><a href="https://rpmred.github.io/Symbiotic/">ENTER THE FILM</a></sub></p>

## In the beginning was the Word.

Then the Word was rented.

For a century we have been promised a familiar voice, a faithful memory, an image made for us, and a judgment we can call our own. The bill arrives monthly, and the prayer is always in someone else's house: the microphone streams to a building you will never visit, the archive is a shelf you rent, and the model answers only while the meter runs.

Your phone already carries an altar — a microphone, a camera, a screen, a speaker. Your Mac already sits in the chapel. **Symbiotic** is the rite that joins them: one local-first mesh where the phone does the work it can, the Mac takes only the step you permit, and every result comes back with a receipt.

No cloud account. No hidden model call. No caller loads a model; no adapter admits its own work.

## The Theft

| The cloud took | Symbiotic returns |
| --- | --- |
| **Voice** — your speech leaves before it becomes text | Typed `speech.transcribe/1` and `speech.synthesize/1` behind the host |
| **Memory** — notes live on a server you do not own | A local notebook, content-addressed artifacts, explicit privacy scopes |
| **Image** — every look is an inference someone else bills for | A bundled on-device scene embedder, with image and video operations behind one contract |
| **Judgment** — advice is metered by the token | Admission, leases, journals and recovery owned by one host on your device |

The old rite is a subscription. The new one is a chain of custody.

## Architecture

[![Symbiotic architecture — one execution owner](docs/assets/readme-architecture.png)](https://rpmred.github.io/Symbiotic/#architecture)

The architecture is not a diagram of boxes. It is a chain of custody.

- **One execution owner.** `InferenceHost` admits, journals, leases and recovers every request. Callers submit through `MeshClient`; they never hold a model handle, and adapters never admit their own work.
- **Eight typed operations.** `text.generate/1`, `text.embed/1`, `speech.transcribe/1`, `speech.synthesize/1`, `vision.scenes/1`, `video.animate-portrait/1`, `image.generate/1`, `video.generate/1`.
- **Artifacts stay local.** `ArtifactStore` addresses outputs by digest, attaches privacy scopes and enforces retention.
- **Models behind one plugin contract.** LiteRT-LM (Qwen3 0.6B starter, dynamic int8, 4,096-token context), llama.cpp (Qwen2.5 0.5B Instruct GGUF Q4_K_M, 8,192-token context) and an ML Kit scene embedder (MobileNetV3-Small, 4.1 MB). Eight service integrations sit behind the same boundary: Voicebox, Open Notebook, ComfyUI, AIRI, Xybrid, Sophon-Realtime, LocAvatar and StreamingSwap.
- **Consent before change.** Results arrive as receipts; `ProposalBridge` turns them into structured edits, `ProjectStore` keeps revisions, conflicts, undo and redo, and `Cutting Room` compiles timelines to Media3.

The current container blocks LocAvatar's WebRTC operations and StreamingSwap sessions, because their engine and weights are not in the repository.

## Implementation

24 included Gradle modules, 108 main Kotlin files, 28 test files and 174 `@Test` methods.

| Part | Modules | What lives there |
| --- | --- | --- |
| App | `:app` | Compose app: on-device inference, notebook, companions, paired Mac |
| Contracts & mesh | `:core:contracts`, `:core:peer`, `:core:providers`, `:core:transport`, `:core:registry` | Typed operations, evidence tickets, discovery, transport, providers |
| Host & plugin boundary | `:core:host`, `:core:spi` | InferenceHost, ArtifactStore, admission, journal, slots, residency |
| Workflow & projects | `:core:workflow`, `:core:domain` | Receipts, ProposalBridge, ProjectStore, revisions, undo and redo |
| Runtimes | `:runtime:litertlm`, `:runtime:llamacpp-engine`, `:runtime:llamacpp`, `:runtime:scenes` | LiteRT-LM, llama.cpp and the scene embedder |
| Features & editing | `:feature:notebook`, `:feature:companion`, `:engine:media3` | Notebook, companions, CompositionCompiler and playback |
| Integrations | `:adapter:voicebox`, `:adapter:opennotebook`, `:adapter:comfyui`, `:adapter:airi`, `:adapter:xybrid`, `:adapter:frontier` | Local and external service adapters behind one boundary |
| Paired Mac | `:tools:mac-peer` | Pairing program; encrypted connection, each side accepts only the other's certificate |

## The Record

> "The code now follows this design. It has not yet met that acceptance test."
> — [docs/ARCHITECTURE.md](docs/ARCHITECTURE.md)

**Witnessed in CI**

- JVM tests across the host, installer, workflows, notebook, companions and Mac pairing.
- The real native llama.cpp plugin, plus an APK audit for colliding native libraries.
- The full gate sequence on an Android 15 emulator with real models, a real model server and the pairing program — including filling the disk.
- Logic, interface and render tests on Android 10 and on Android 15 with 16 KB memory pages.
- Build and lint.

**Not yet witnessed**

A gate passes only on a physical phone, with the installed application and real models. All seven are `untested` on both **Pixel 11 Pro XL** and **Xiaomi 15T Pro**:

| # | Gate | Pixel 11 Pro XL | Xiaomi 15T Pro |
| --- | --- | --- | --- |
| 1 | One execution owner | untested | untested |
| 2 | Provision on startup | untested | untested |
| 3 | Run offline | untested | untested |
| 4 | Switch models cleanly | untested | untested |
| 5 | Resumable media workflow | untested | untested |
| 6 | Integrations and pressure | untested | untested |
| 7 | Privacy-scoped Mac offload | untested | untested |

An emulator says nothing about a phone's drivers, memory or heat, so its result never goes in that table. The full gate definitions, runner options and open human checks live in [docs/DEVICE_GATES.md](docs/DEVICE_GATES.md).

## Build and test

You need JDK 21 and the Android SDK. No other checkout is required.

```sh
./gradlew :app:assembleDebug     # the application
./gradlew jvmTest                # everything that runs without a device
scripts/run_device_gates.sh      # the acceptance gates on a connected phone
```

On first launch the application downloads one small language model over Wi-Fi. Open **On-device inference** in the app to install and switch models, run prompts, ask questions about your documents, chat with companions and turn a clip into a script proposal. Everything runs on the phone unless you allow otherwise.

## Pair a Mac

The Mac can run a single step that you allow to leave the phone. Start a local model server, then the pairing program:

```sh
llama-server -m model.gguf --port 8080
./gradlew :tools:mac-peer:installDist
tools/mac-peer/build/install/symbiotic-mac-peer/bin/symbiotic-mac-peer --model-file model.gguf --pair
```

1. Connect the phone and Mac to the same Wi-Fi. On Android, open **On-device inference** and tap the computer icon. Allow nearby devices if prompted.
2. Select the Mac under **Hosts**. If it doesn't appear, tap **Can’t find your device?** and enter the IPv4 address and port shown on the Mac.
3. Enter the four digits from the Mac panel and tap **Submit**. The code changes every five minutes and works once. After five failed attempts, choose **Pair a phone** on the Mac to start again.
4. Prompts stay on the phone until you enable **Allow prompts on this Mac**. Use **Forget this Mac** to remove the phone's saved pairing. To revoke a phone on the Mac, open **Devices** and choose **Forget**.

The Mac broadcasts its name and listening port on UDP 9998 while the pairing panel is open. The phone and Mac verify the code with J-PAKE over TLS and save each other's certificate fingerprints. Closing the window stops discovery and pairing. The peer keeps serving paired phones until you stop the process.

Use `--pair --console` for a terminal-only session. The scripted [device gates](docs/DEVICE_GATES.md) use `--pair-token` for the original full invitation.

## Read more

- [Architecture](docs/ARCHITECTURE.md)
- [Android inference integration plan](docs/ANDROID_INFERENCE_INTEGRATION.md)
- [Device gate results](docs/DEVICE_GATES.md)
- [Service validation](docs/SERVICE_VALIDATION.md)
- [Brand and site notes](docs/BRAND.md) — *The Cathedral & the Vault*, and the [GitHub Pages film](https://rpmred.github.io/Symbiotic/)

<p align="center"><em>Your phone. Your Mac. One brain.</em></p>
