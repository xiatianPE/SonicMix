# SonicMix

SonicMix is an Android local-music-player engineering project targeting Android 10 (API 29) and newer. The current 0.2 baseline contains a MediaStore library scanner, two MediaCodec decoder decks, and an Oboe-based native stereo output mixer.

> This is an early playback foundation, not a finished AutoMix player. BPM/beat-grid/key/phrase analysis, pitch-preserving time stretch, automatic mix planning, EQ transitions, audio focus, and production UI are not implemented yet. Build and device behavior must be verified by CI and real-device testing.

## Requirements

- Android Studio / JDK 17
- Android SDK Platform 35
- Android NDK 27.2.12479018
- CMake 3.22.1
- Gradle 8.9 (the CI workflow generates the Gradle Wrapper before building)

## Third-party C++ libraries (Git submodules)

Run these commands from the repository root if you want the libraries checked out as source submodules:

```bash
git submodule add https://github.com/google/oboe.git third_party/oboe
git submodule add https://github.com/aubio/aubio.git third_party/aubio
git submodule add https://codeberg.org/soundtouch/soundtouch.git third_party/soundtouch
git submodule update --init --recursive
```

The current project obtains Oboe through the Gradle Prefab dependency (com.google.oboe:oboe:1.9.3). Adding the Oboe submodule is an alternative source-integration route, not required by the current CMake build. Aubio and SoundTouch are optional and are not wired into the current native target yet. Once integrated, update app/src/main/cpp/CMakeLists.txt to build/link them. Submodules are checked out recursively by GitHub Actions.

## Local build

If a Gradle Wrapper is present:

```bash
./gradlew assembleDebug
```

The cloud workflow currently installs Gradle 8.9, generates a wrapper, then runs the same ./gradlew --no-daemon assembleDebug command. For repeatable local builds, generate and commit the wrapper once:

```bash
gradle wrapper --gradle-version 8.9
git add gradlew gradlew.bat gradle/wrapper
git commit -m "Add Gradle wrapper"
```

## GitHub Actions: cloud APK build

Workflow: .github/workflows/android-ci.yml

- Runs on every push to main, pull requests targeting main, and manual dispatch.
- Checks out Git submodules recursively.
- Installs JDK 17, Android SDK Platform 35, Build Tools 35.0.0, NDK 27.2.12479018 and CMake 3.22.1.
- Builds app-debug.apk and uploads it as a GitHub Actions artifact for 14 days.

Open the repository's Actions tab, choose the latest Android CI run, and download the SonicMix-app-debug-... artifact after the run succeeds.

## First push from a local project folder

Create an empty GitHub repository first, then run these commands in the local project root (replace the URL if your repository differs):

```bash
git init
git branch -M main
git add .
git commit -m "Initial SonicMix Android project"
git remote add origin https://github.com/xiatianPE/SonicMix.git
git push -u origin main
```

If origin already exists, update it instead of adding it again:

```bash
git remote set-url origin https://github.com/xiatianPE/SonicMix.git
git push -u origin main
```

## Current 0.2 limitations

- MediaCodec PCM conversion currently assumes 16-bit PCM output; some devices/codecs may use another PCM encoding.
- The 48 kHz conversion currently uses a simple linear resampler; a production player should use a higher-quality resampler.
- PCM is transferred through JNI float arrays; production code should use preallocated direct/native buffers to reduce copies and garbage collection.
- The output clamp is not a look-ahead limiter.
- Audio focus and robust audio-device disconnect/recovery are not implemented.
