# Device gate results

A gate passes only on a physical phone, with the installed application and real models. [The plan](ANDROID_INFERENCE_INTEGRATION.md#seven-implementation-gates) says what each gate must prove.

| Gate | Pixel 11 Pro XL | Xiaomi 15T Pro |
| --- | --- | --- |
| 1. One execution owner | untested | untested |
| 2. Provision on startup | untested | untested |
| 3. Run offline | untested | untested |
| 4. Switch models cleanly | untested | untested |
| 5. Resumable media workflow | untested | untested |
| 6. Integrations and pressure | untested | untested |
| 7. Privacy-scoped Mac offload | untested | untested |

## Run P0 through P3 on a phone and a Mac

Use a phone and Mac on the same Wi-Fi network. Start a local chat server on the Mac with the weights in `$MODEL`. For example, run `llama-server -m "$MODEL" --host 127.0.0.1 --port 8080`. Set `SERIAL` to the phone's ADB serial. Build and install the isolated test app once from the repository root.

```sh
./gradlew -PsymbioticProof=true :tools:mac-peer:installDist :app:assembleDebug :app:assembleDebugAndroidTest
adb -s "$SERIAL" install -r app/build/outputs/apk/debug/app-debug.apk
adb -s "$SERIAL" install -r app/build/outputs/apk/androidTest/debug/app-debug-androidTest.apk
scripts/check_paired_mac.sh "$SERIAL" "$MODEL"
```

If the phone routes traffic over a VPN that does not carry Wi-Fi broadcasts, set `PHONE_IP` to the phone's reachable VPN IPv4 address when running the script. This passes `--advertise-to <phone-ip>` to the Mac peer during pairing only. The Mac sends the usual discovery message directly to that address. The phone still verifies the pairing code and saves the Mac identity. The VPN must allow UDP to the phone on 9998 and TCP back to the Mac on the peer port.

With a local Ollama server, supply the matching local weights file and installed model tag. The peer hashes the supplied file and checks that the server lists the requested ID. The operator must ensure the tag actually uses that file. This example also exercises Kokoro ONNX on the phone.

```sh
MESH_VOICE=kokoro-82m scripts/check_paired_mac.sh "$SERIAL" "$WEIGHTS" http://127.0.0.1:11434 qwen2.5-coder:7b
```

Run from a clean checkout after building both APKs and the peer. The runner compares the installed proof APK hashes with the local files, grants local network access where necessary and requires an unpaired `ai.symbiotic.app.proof`. The app downloads any missing models. Allow several GB of storage and internet access on first use. A second run verifies cached weights. Nothing pushes models over ADB or clears the regular app. The peer uses a temporary identity on port 18790 (override with `MAC_PORT`).

The default run is headless. Some phones freeze instrumentation during screen-off tests despite a partial wake lock. On a dedicated test device, `MESH_RESUME_FROZEN=1` checks the proof app’s Android cgroup every three seconds. If frozen, the runner wakes the screen and brings the proof app forward. This leaves the lock screen and device settings intact. The summary flags these foreground assists. Such runs cannot establish background reliability.

| Check | Evidence required |
| --- | --- |
| P0, local lifecycle | Verify file sizes and SHA-256 digests, activate LiteRT-LM → llama.cpp → LiteRT-LM, check three factual answers and receipts, drain idle models. Cancel streaming jobs, kill the CPU worker after output starts, require a successful retry and run again after a memory trim. |
| P1, pairing and recovery | Discover the Mac, reject a wrong code and code reuse, reject a device-only request and run a permitted one. Kill the peer process after Android sees the first token. Check the failure and offline behavior. Restart the same peer, reopen the same job from a fresh Android process and verify one committed receipt, including duplicate admission. This retries generation from the start. The last speech check forgets the pairing and verifies that the peer is unavailable. |
| P2, measured placement | Clear prior calibration for the proof workload. Run three pinned 192-token requests per candidate on LiteRT CPU, LiteRT GPU, llama.cpp and the Mac. GPU auto-selection requires successful measurements. A GPU failure is reported separately and excludes that candidate. With the default temporarily cleared, allow both locations and remove all pins. Require the predicted fastest eligible phone provider, then require a real Mac receipt before a deadline between the cold estimates. Without a measured offload window the check fails. |
| P3, asset quality and latency | Generate four short announcements on the Mac. Synthesize them on Android with Phonon or Kokoro and transcribe with Whisper Tiny. Recompute WAV digests and audio metrics on the host. Require distinct clips and jobs, the specified facts in the script and transcript, no known conflicting terms, word error rate ≤25%, 1–12 seconds of audio, RMS ≥0.005 and clipping below 0.1%. |

Each run creates a private `build/paired-mac.*` directory with device and build information, instrumentation logs, receipts, WAV files, timings and `summary.json`. Python 3 uses only the standard library. The default performance budget is 30 seconds per announcement, summed across the three receipts including queue and load times. Downloads and work between jobs are excluded. This initial threshold can be regraded with `python3 scripts/verify_mesh.py build/paired-mac.RUN --budget-ms 30000`. Unknown estimates stay null. The host checks the transcript produced by Android and cannot judge voice naturalness, artistic quality or every factual error.

A successful run covers only these scenarios. The seven broader gates above have additional requirements. CI runs the verifier tests and host tests. The live P0–P3 run needs the phone and model server.

## Run the gates

Connect one phone with USB debugging on and Wi-Fi available, then:

```sh
./gradlew :app:assembleDebug :app:assembleDebugAndroidTest
scripts/run_device_gates.sh
```

The script removes the installed application and its data first, because gate 2 checks a clean installation. Pass `-k` to keep them. It switches airplane mode on for gate 3 and off again afterwards, so connect over USB and not over Wi-Fi.

| Option | Effect |
| --- | --- |
| `-s SERIAL` | Picks one of several connected devices |
| `-m ask` | Also runs gate 7, last, and asks for the pairing code that `symbiotic-mac-peer --pair-token` prints. A code expires after ten minutes |
| `-l` | Also runs the logic tests of every module on the phone, with its own SQLite, TLS and core library |
| `-n` | Runs no gate and needs no model. Combine it with `-l` or `-u` |
| `-b` | Also compares the schedulers under a mixed load |
| `-c` | Also measures both models in memory together and, if they fit, benchmarks that |
| `-u` | Also runs the interface and render tests. Build `:engine:media3:assembleDebugAndroidTest` first |

The script stops the application in the middle of its first download, and later kills it while it writes a proposal, to check that both continue.

The evidence goes to `build/gates/`: the device and build, the result of each test, one record for every job and live session however it ended, timings and the system log. The records hold no prompts or media. The notes quote the answers to the test's own prompts.

## What still needs a person

The script covers the main path of every gate. These parts of the plan need someone at the phone, or a service to talk to:

- Gate 5: check preview against export by eye for real footage. `-u` compares generated frames only.
- Gate 6: talk over a spoken reply, check behaviour while the phone is hot, and test the Voicebox, ComfyUI and Sophon endpoints that are running.
- Gate 7: unplug the Mac's network while a job runs there. The test cuts the phone's side only.

## Decide on the scheduler

The plan says to ship the simplest scheduler that satisfies the measured load. The application currently uses priorities, with aging so that background work still finishes. That choice has not been measured on a phone. On the emulator, every interactive job missed its 30-second deadline with `FIFO`, and none did with priorities. After `-b` has run on both, compare the interactive waiting times in `notes.txt`, and change `schedulerMode` in `InferenceHost` to `FIFO` if priorities do not help.

## Evidence that is not a device pass

Every pull request runs the host, installer, workflow, notebook, companion and Mac pairing tests on the JVM, the llama.cpp plugin against its real native library, and a check of the APK for colliding native libraries. It also uses emulators:

- **Android 15 with the real models:** every gate, with the pairing program and a real model server on the same machine in place of a Mac, the scheduler comparison, the logic tests of every module, and the interface and render tests. This run also fills the disk, which the script does not do to a phone.
- **Android 10, and Android 16 with 16 KB memory pages:** the logic, interface and render tests, without models.

An emulator says nothing about a phone's drivers, memory or heat, so its result never goes in the table above.
