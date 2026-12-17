# SonicMix

SonicMix is an Android local-music-player project targeting Android 10 (API 29) and newer. It uses MediaStore for the library, two MediaCodec decoder decks, and selectable Oboe, native AAudio, and AudioTrack output backends.

## Toolchain

- JDK 17
- Android SDK Platform 35 / Build Tools 35.0.0
- Android NDK 27.2.12479018
- CMake 3.22.1
- Committed Gradle Wrapper: Gradle 8.9

## Oboe dependency: Prefab only

This repository uses **one Oboe integration route**: the Maven Prefab package declared in `app/build.gradle.kts`:

```kotlin
implementation("com.google.oboe:oboe:1.9.3")
```

Prefab is enabled with `android.buildFeatures.prefab = true`, and CMake resolves it using `find_package(oboe REQUIRED CONFIG)`. Do not add an Oboe Git submodule or build a second copy from `third_party/oboe`; the two approaches must not be mixed.

The experimental native AAudio backend uses Android's NDK-provided `<aaudio/AAudio.h>` API and links the platform `aaudio` library. It adds no downloaded library, Maven artifact, source dependency, or submodule. Oboe remains the normal new-engine backend and the fallback when direct AAudio cannot start.

No `.gitmodules` file is required. The current FIR resampler is implemented in Kotlin and does not introduce SoundTouch or SpeexDSP source dependencies.

## Build

Linux / macOS:

```bash
./gradlew --no-daemon assembleDebug assembleRelease bundleRelease
```

Before each repair commit, run the same full command; do not keep a commit whose build or CI is red.

Windows:

```bat
gradlew.bat --no-daemon assembleDebug
```

The Gradle Wrapper files are committed at:

- `gradlew`
- `gradlew.bat`
- `gradle/wrapper/gradle-wrapper.jar`
- `gradle/wrapper/gradle-wrapper.properties`

If the wrapper must be regenerated after changing the Gradle version, use a local Gradle installation once, then commit all wrapper files:

```bash
gradle wrapper --gradle-version 8.9
git add gradlew gradlew.bat gradle/wrapper
git commit -m "Update Gradle wrapper"
```

## CI

GitHub Actions workflow: `.github/workflows/android-ci.yml`.

The workflow checks out the committed wrapper, installs JDK 17, Android SDK Platform 35, NDK 27.2.12479018 and CMake 3.22.1, runs `python3 scripts/verify_audio_recovery.py`, generates the `releaseRuntimeClasspath` license report, then runs `./gradlew --no-daemon --stacktrace assembleDebug assembleRelease bundleRelease`. After packaging, `scripts/verify_third_party_licenses.py` checks that every resolved dependency has a reviewed license declaration and that the APK/AAB contain the required license texts, NOTICE files, Public Suffix List data and registered native libraries. It does not install a separate Gradle distribution or generate a wrapper during CI. A successful run uploads the debug APK, release APK and AAB as Actions artifacts.

## Audio pipeline notes

- Each MediaCodec decoder coroutine is the sole producer for its deck's lock-free SPSC ring.
- Oboe and native AAudio callbacks pull from the same new-engine renderer. Neither callback nor the renderer allocates, locks, logs or calls JNI.
- JNI receives a reused direct `ByteBuffer`; the previous `FloatArray` pin/copy path is removed.
- Decoder output supports PCM 16-bit, float and packed 24-bit. Channel conversion folds mono to stereo and downmixes multichannel layouts.
- A stateful 32-tap windowed-sinc FIR converts decoded PCM to the active output sample rate. Its phase and history are retained between MediaCodec output buffers.
- The output bus has a stereo-linked, preallocated look-ahead limiter with configurable ceiling, knee, attack and release; its processing path is allocation- and lock-free.
- Ring-buffer underruns are counted in native code and periodically logged from the Kotlin control thread.
- Audio focus supports pause, duck and resume. Becoming-noisy pauses playback; audio-device changes are handled by the active output router and reopen the selected backend when needed.
- `PlaybackAudioRouter` is the sole output owner and always uses the new PCM engine. The old native engine, JNI bridge and `NativeAudio` Kotlin facade have been removed from the source tree and CMake target.
- Output recovery is owned by a Kotlin `CoroutineScope` on `Dispatchers.IO`; it retries failed starts and disconnected streams with exponential backoff from 200 ms up to 2 s. After five consecutive failures it reports output unavailable while continuing to retry; a successful open resets the failure counter.
- The recovery monitor preserves the paused/playing intent and selected backend/device. Oboe remains the default backend; AAudio and AudioTrack can fall back to Oboe when their requested backend cannot start. The AudioTrack backend is pulled by a dedicated audio-priority worker.
- If recovery remains unavailable, the library and full player show `音频输出不可用 · 点击重试`. Retry is routed through `PlaybackAudioRouter`, without a legacy-engine fallback.
- `scripts/verify_audio_recovery.py` checks the single-engine CMake target, removal of legacy files, native callback real-time constraints, JNI bridge coverage, the RingBuffer generation handshake, IO-dispatched bounded recovery, AudioTrack worker behavior and UI retry wiring.

## Real-device validation checklist

1. Play 44.1 kHz, 48 kHz and 96 kHz stereo files; verify stable pitch, speed and no clicks at format boundaries.
2. Play a mono file; confirm identical centered output on left and right.
3. Play 5.1 / 7.1 files if available; confirm center/surround fold-down and no clipping.
4. Test 16-bit PCM, float PCM and packed 24-bit PCM decoder outputs where device codecs expose them.
5. Play at least one FLAC, one OGG and one AAC file.
6. Seek / change tracks repeatedly while both decks are active; check that no old decoder continues writing into the new track's ring.
7. Raise CPU load and verify underrun logs; confirm playback recovers without crashes.
8. Mix both decks at high gain and verify the output stays below the limiter ceiling without hard-clamp distortion.
9. While playing, trigger another app's audio focus gain, transient loss and duck request; verify pause, resume and duck behavior.
10. Unplug wired headphones, connect/disconnect Bluetooth and switch Bluetooth routes; verify pause on becoming-noisy and automatic Oboe stream recovery.
11. Lock/unlock the device and background/foreground the app; verify playback and focus state remain coherent.
12. While playing, disconnect the active output route or disable Bluetooth. Confirm playback position is held, automatic recovery retries continue, and successful recovery resumes from the held position.
13. With output unavailable, verify the library and full player show “音频输出不可用 · 点击重试”; tap “点击重试” and confirm the existing track resumes without restarting the app.
14. Repeat a route failure while paused; confirm recovery does not unpause playback. Stop/release during backoff and confirm the recovery thread does not reopen the stream afterward.
15. Verify the Oboe data callback remains free of JNI, locks, logging and heap allocation; confirm RingBuffer producer/consumer ownership and generation-based clear behavior remain unchanged.

## License and third-party notices

SonicMix's original code is licensed under the [Apache License 2.0](LICENSE).
Third-party libraries and tools retain their own licenses and attribution
requirements; see [THIRD_PARTY_NOTICES.md](THIRD_PARTY_NOTICES.md). The notice
inventory is based on declared dependencies and must be completed against the
resolved release runtime dependency graph before binary redistribution.
