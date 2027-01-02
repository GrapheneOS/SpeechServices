# Speech Services

Speech Services provides fast, efficient, and high-quality text-to-speech for
[GrapheneOS](https://grapheneos.org) using state-of-the-art models running
completely on-device.

It uses [RuneVox](https://github.com/GrapheneOS/runevox) v8.6, a text-to-speech
engine written in Rust, and includes 19 English voices from the US, UK, Canada,
Australia, India, Ireland, and South Africa. The voice settings screen plays a
preview of each voice and sets the default for regions with more than one. Both
speech and voice choices work before the first unlock after a reboot.

## Build

### Prerequisites

- JDK 17 and the Android SDK (`ANDROID_HOME`) with Platform 37.2, Build Tools
  37.0.0, and NDK 30.0.16248370.
- Rust 1.101.0 with both Android targets:
  ```sh
  rustup toolchain install 1.101.0 --target aarch64-linux-android,x86_64-linux-android
  ```
- A clean RuneVox checkout at the commit pinned in `app/build.gradle.kts`. The
  build looks in `../runevox`. To use another location, set `RUNEVOX_DIRECTORY`
  or `-PrunevoxDirectory`.
- The RuneVox v8.5 English model files, extracted to `../runevox-models`. To use
  another location, set `RUNEVOX_MODELS_DIR` or `-PrunevoxModelsDir`.

The build compiles RuneVox for `arm64-v8a` and `x86_64`. It stops if the RuneVox
checkout or a model file doesn't match what this version was tested with.

### Lint and build

Gradle uses the active Rust toolchain, so select the right one first:

```sh
export RUSTUP_TOOLCHAIN=1.101.0
./gradlew ktlintCheck :app:detekt :app:assembleRelease
```

To build a debug-signed, minified APK (`app.grapheneos.speechservices.debug`):

```sh
./gradlew :app:assembleStaging
```

## Instrumentation tests

These run on a connected device. They cover every voice, changing the voice of
an app that is already connected, speech rate and pitch, word highlighting, text
with its own spoken form (`TtsSpan`), date order, stopping speech, unloading
under memory pressure, voice previews, and the voice settings screen.

```sh
./gradlew :app:connectedDebugAndroidTest
./gradlew -PtestBuildType=staging :app:connectedStagingAndroidTest
```
