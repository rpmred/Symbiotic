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
| `-c` | Also measures both models in memory together and, if they fit, benchmarks that |
| `-u` | Also runs the interface and render tests. Build `:engine:media3:assembleDebugAndroidTest` first |

The script stops the application in the middle of its first download, and later kills it while it writes a proposal, to check that both continue.

The evidence goes to `build/gates/`: the device and build, the result of each test, one record for every job and live session however it ended, timings and the system log. The records hold no prompts or media. The notes quote the answers to the test's own prompts.

## What still needs a person

The script covers the main path of every gate. These parts of the plan need someone at the phone, or a service to talk to:

- Gate 5: check preview against export by eye for real footage. `-u` compares generated frames only.
- Gate 6: talk over a spoken reply, check behaviour while the phone is hot, and test the Voicebox, ComfyUI and Sophon endpoints that are running.
- Gate 7: unplug the Mac's network while a job runs there.

## Decide on the scheduler

The plan says to ship the simplest scheduler that satisfies the measured load. The application currently uses priorities, with aging so that background work still finishes. That choice has not been measured on a phone. After `-b` has run on both, compare the interactive waiting times in `notes.txt`, and change `schedulerMode` in `InferenceHost` to `FIFO` if priorities do not help.

## Evidence that is not a device pass

Every pull request runs the host, installer, workflow, notebook, companion and Mac pairing tests on the JVM, the llama.cpp plugin against its real native library, and a check of the APK for colliding native libraries. It also runs the gate script on an emulator with the real models. An emulator says nothing about a phone's drivers, memory or heat, so its result never goes in the table above.
