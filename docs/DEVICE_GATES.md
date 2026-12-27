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
| `-m CODE` | Runs gate 7 with the pairing code that `symbiotic-mac-peer --pair` prints |
| `-b` | Also compares the schedulers under a mixed load |
| `-c` | Adds a benchmark round with both models in memory. Use it only where they fit |

The evidence goes to `build/gates/`: the device and build, the result of each gate, one receipt per job, timings and the system log. Prompts and media stay out of the receipts.

## What still needs a person

The script covers the main path of gates 2 to 7. These parts of the plan need someone at the phone, or a service to talk to:

- Gate 2: force-stop the application during a download and open it again.
- Gate 5: compare preview and export frames with `:engine:media3:connectedDebugAndroidTest`.
- Gate 6: talk over a spoken reply, check behaviour while the phone is hot, and test the Voicebox, ComfyUI and Sophon endpoints that are running.
- Gate 7: unplug the Mac's network while a job runs there.

## Evidence that is not a device pass

Every pull request runs the host, installer, workflow, notebook, companion and Mac pairing tests on the JVM, the llama.cpp plugin against its real native library, and a check of the APK for colliding native libraries. It also runs the gate script on an emulator with the real models. An emulator says nothing about a phone's drivers, memory or heat, so its result never goes in the table above.
