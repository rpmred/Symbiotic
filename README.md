```text


                                                                          /\
                                                                         /  \
                ______ _______  ____ ________ _______                   /    \
                                                                       / airi \
             ____________  ____________  ______________\              / xybrid \
        /   /            \/            \/               \            / voicebox \
       /   /  ___/\\____ ______   _ _______/\\_______    \          / loc avatar \
      /   /  \\_        \\_    / / \\_              \ \   \         \  notebook  /
     /   /     /    _____ /   / /    /              / /   /          \ comfy ui /
    /   /     /    /     /   / /    /   __    __   / /   /            \ sophon /
   /   /     /     \__  /   /      /     //    // / /   /              \ swap /
      /     /_____     /          /     //    // / /   /                \    /
 /   /     /     /    /          /     //    // / /   /                  \  /
/   /    _/         _/          /     /     /  / /   /                    \/
\  /     \  _______ \  ____    /____  \ __  \_/_/   /                     /\
 \/       \/\_____   \/ ___   /       \/  \        /                     /  \
  \                    /     /                    /                     /    \
   \             |     \____/            |       /                     /      \
    \            |                       |       \____________________/___     \
     \           :                       :                                \     \
      \          .          _____     ____                        ____     \     \
       \                  \ \    \  /    /                      /    /      \     \
        \                   /    /  \___/                       \___/        \     \
         \____________     /    /                    /\                       \
          \ ___      /    /    /\______ ___/\\____ ___/\\___ ______ ____/\\____\     \
                    /    /      \\_    \\_        \\_       \\_    \\_        \ \     \
                   /   /          /      /          /   ____  /      /    ____/ /\     \
                  /   /    __    /      /    __    /   /     /      /    /    _/ /     /
                 /   /      //  /      /      //  /   /     /      /    /       /     /
                /   /    _ /   /      /    _ /   /   /_    /      /    /__     /     /
               /   /          /      /          /         /      /         / \/     /
              /  _/         _/     _/         _/        _/     _/         /  /
              \  \  _______ \  ___ \  _______ \  ______ \  ___ \  ________ _/
               \  \/\_____   \/\_   \/\_____   \/\____   \/\_   \/\______  /     /
                \__________________/\__________________/\_________________/     /
                    __ ________ ____  _______ ________ ____  _______|________ _/
                          |                    |                    :
                          :                    |                    .
                          .                    :
                                               .

                                  l o c a l   a i   m e s h

                              your phone. your mac. one brain.

                    eight ai projects // six contracts // one android app
```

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

Enter the printed code under **Paired Mac** in the app. The connection is encrypted, and each side accepts only the other's certificate.

## Read more

- [Architecture](docs/ARCHITECTURE.md)
- [Android inference integration plan](docs/ANDROID_INFERENCE_INTEGRATION.md)
- [Device gate results](docs/DEVICE_GATES.md)
