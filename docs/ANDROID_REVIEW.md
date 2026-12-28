# Android build and architecture review

26 December 2026, commit `32a2bcb`. Built from a fresh clone and measured on a Pixel 11 Pro XL (Tensor G6, 16 GB, Android 17 / API 37.2).

The module boundaries are good, and the render engine is fast on this phone. Two things matter more than any tuning: the app cannot reach your Mac over Wi-Fi, and the video editor is not in the app.

Findings are marked **proven** (failing test or device run) or **from code** (read, not reproduced).

## Build result

| Check | Result |
|---|---|
| Debug and release APKs | Both build. The full run took 1 min 23 s without the build cache, with libraries already downloaded |
| Unit tests | 16 of 16 pass |
| `SymbioticUiTest` on the Pixel | Passes |
| Lint | **Fails** on `Media3PreviewEngine.kt:29`. The `PreviewEngine` interface uses Media3's `Size` without an `UnstableApi` opt-in |
| R8 | **Cannot be turned on.** `app/build.gradle.kts` names `proguard-rules.pro`, which does not exist |
| Release APK | 185 MB, unsigned |
| CI | None |

## Fix first

1. **The app cannot reach the Mac over Wi-Fi (proven).** It targets API 37, where Android blocks local network access unless the app holds `ACCESS_LOCAL_NETWORK`. The manifest does not declare it. Probing a test server on the Mac timed out after 10 s. The same probe with the permission granted returned HTTP 200 in 423 ms. Declare it, request it when the user applies a host, and show a clear message if it is denied. Tailscale and `.local` hosts were not tested.
2. **The editor is not in the app (proven).** `:app` does not depend on `:core:domain` or `:engine:media3`, and the release APK contains none of their classes. There is also no command to add, remove or reorder beats, and `ProjectStore` is never saved to disk.
3. **Undo can apply an AI edit to the wrong content (proven).** Undo restores the old revision number, so a later edit reuses it. A batch previewed against script "X" was then accepted onto script "Y". Revisions should only go up.
4. **The command log is wrong after an undo (proven).** Undo and redo are not logged, so `replay()` rebuilds a different project.
5. **A short anchor clip breaks sync (proven).** With a 1.5 s anchor under a 2 s voice, the next beat's picture appeared 500 ms early, and the video track ended at 3.5 s against 4.0 s of audio. The compiler should fill the difference or reject it.
6. **Overlays ignore their timing (proven).** An overlay set for 1.0–1.5 s was visible at 0.3 s and 2.5 s. `Media3CompositionBuilder` never uses its offset or duration.
7. **Captions do nothing (proven).** `SetCaptionStyle` is accepted, but the compiled output is identical.
8. **Service tokens are exposed (from code).** They are stored as plain text with `allowBackup="true"`. The backup rules files exist but are not linked in the manifest, so tokens can be included in cloud backup. They are also sent over plain HTTP and shown unmasked.

## Controls and values that break your no-dead-UI rule

- **The enable switch** saves, but has no effect on six of the eight services. Only Voicebox and Xybrid routing reads it, and only in "Host + Local" mode. Probing ignores it everywhere.
- **LocAvatar** reports `ready = true` when the server does not send that field.
- **"Discovered" capabilities** for AIRI, Sophon and LocAvatar are hard-coded lists. They are not shown on screen today.
- **Xybrid audio** is always labelled 24 kHz, whatever the model produced.
- **"Phase 1 · Core Triad"** and similar headings are roadmap labels, not something a user needs.

## Other bugs

- **Cancelling speech starts it on the phone instead (proven).** `runCatching` swallows the cancellation and falls through to Xybrid. The same pattern appears in every probe and in `runTracked`.
- **Shared host drops information (proven).** `https://` is silently downgraded to `http://`, and IPv6 addresses are cut at the first colon.
- **Xybrid uses the first cached model for both speech and transcription (from code).** With one of each installed, one of the two features gets the wrong model.
- **Raw PCM playback cannot be stopped (from code).** The `AudioTrack` is never kept or released.
- **The recorder can spin at full CPU (from code).** If the microphone returns an error, the loop retries with no delay or exit.
- **Fast ComfyUI jobs can finish unseen (from code).** The job is submitted before the event socket is confirmed open.

## Architecture

**Keep:** the pure Kotlin domain, the single-writer store, one composition for both preview and export, and Media3 confined to one module.

**Change:**

- **Split `MeshViewModel`.** It is 510 lines, with one state object for all eight services. One shared busy message means parallel jobs overwrite each other.
- **Move long work out of the ViewModel.** Model downloads and ComfyUI tracking are tied to the app's one screen being alive. Export has no progress reporting or background support yet.
- **Realtime voice and avatar are not built yet.** The app never plays received audio, sends microphone audio, or calls the WebRTC code. `ARCHITECTURE.md` reads as if this works.
- **Widen the render tests.** The preview/export match test uses 128×128 solid-colour stills. The 1080×1920 test only checks that preview becomes ready.

## Pixel 11 Pro XL performance

| Measurement | Now | Tested change |
|---|---|---|
| Release APK | 185 MB | **57 MB** with R8 and arm64 only |
| App code (dex) | 56.5 MB | 3.4 MB |
| Cold start, median of 8 | 188 ms (debug build: 529 ms) | **143 ms** |
| Export 10 s at 1080×1920 | 3.3–4.1 s | HEVC 2.7–2.8 s, AV1 2.0–4.3 s |
| Same export with picture-in-picture | 4.9–5.3 s | HEVC 4.8–5.4 s, AV1 4.1–4.3 s |
| Seek to first frame, median of 12 | 406 ms | Not tried |
| Seek with picture-in-picture | 808 ms | Not tried |

The slim build launched and started Xybrid's native code without crashing. Exports were run twice each, so treat small differences as noise.

**GPU and video**

- Export already uses the phone's hardware encoders. It is not the bottleneck.
- HEVC and AV1 files came out the same size as H.264 because the default bitrate does not change with the codec. Set a lower bitrate to benefit, and keep H.264 as the compatible option.
- Seeking is too slow for scrubbing. Picture-in-picture rebuilds the whole player on every seek. Show thumbnails while dragging and seek once on release.

**TPU**

- The app does not target the TPU. Xybrid's llama.cpp libraries are CPU only, built for up to Armv8.6, while this chip also has SVE2 and SME2.
- Its ONNX Runtime includes NNAPI, which Android deprecated in version 15. No model was installed, so I could not see which path it picks or measure speed.
- Every speech call loads the model and closes it again. Keep it loaded between calls and release it under memory pressure. This is likely the cheapest speed gain.
- The supported TPU route is LiteRT 2.3.0 or later with the Google Tensor runtime. It is in beta, needs models compiled ahead of time and delivered through Google Play, and falls back to GPU or CPU. The docs do not list Tensor G6, so try one speech model first.

**16 KB pages**

- Android showed a "not 16 KB compatible" warning when the debug build launched. It names `libjnidispatch.so`, from JNA 5.13.0, which Xybrid pulls in. The other libraries were listed with "Unknown error".
- This phone uses 4 KB pages, so nothing breaks today. Try JNA 5.19.1 and raise the rest with Xybrid.

## Suggested order

1. Local network permission, lint fix, and R8 with arm64 only.
2. Store and render bugs (3 to 7 above), each starting from its failing test.
3. Tokens, the enable switch, and cancellation.
4. Connect the editor to the app, with saving and beat commands.
5. Keep Xybrid models loaded, then try LiteRT on the TPU.

## Checked and found fine

- Pausing near the end of a video and pressing play resumes in the right place.
- The keyboard does not cover the Voicebox text field or its button.

## Sources

- [Local network permission](https://developer.android.com/privacy-and-security/local-network-permission)
- [LiteRT NPU acceleration](https://developers.google.com/edge/litert/next/npu)
- [NNAPI deprecation](https://developer.android.com/ndk/guides/neuralnetworks)
