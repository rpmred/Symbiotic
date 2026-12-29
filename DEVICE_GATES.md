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

## Check pairing and real jobs without opening a screen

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

The check requires an unpaired `ai.symbiotic.app.proof` and grants it local network access where necessary. It uses a temporary peer identity on port 18790 (override with `MAC_PORT`). The phone discovers the Mac, rejects an incorrect code, pairs, rejects code reuse, refuses a device-only prompt and sends a permitted prompt. The script stops the peer between jobs. A fresh Android process must report no provider for a Mac-only job. After restart at the same address the phone must recognise the saved peer, run more jobs and forget the pairing. The JVM suite in `MacPeerTest` separately covers a broken link during streaming and switching Macs with identical weights.

The Mac writes two announcements. Xybrid downloads the voice (Phonon by default) and Whisper Tiny through its own registry on first use. Both speech stages run on Android. The test saves WAV files and JSON reports in a fresh `build/paired-mac.*` directory. The reports compare observed execution time with recent medians for that runtime, model and operation. An unknown estimate stays null. Queueing and downloads are separate. The speech checks cover audibility, full-scale samples, duration, required words and transcription errors. They cannot establish naturalness or artistic quality. A passing run covers this path only. The full gates below include additional requirements.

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
