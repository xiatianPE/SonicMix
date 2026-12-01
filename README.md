# SonicMix

SonicMix is an Android local-music-player project targeting Android 10 (API 29) and newer. It uses MediaStore for the library, two MediaCodec decoder decks, and Oboe for native 48 kHz stereo output.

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

No `.gitmodules` file is required. The current FIR resampler is implemented in Kotlin and does not introduce SoundTouch or SpeexDSP source dependencies.

## Build

Linux / macOS:

```bash
./gradlew --no-daemon assembleDebug
```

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

The workflow checks out the committed wrapper, installs JDK 17, Android SDK Platform 35, NDK 27.2.12479018 and CMake 3.22.1, then runs `./gradlew --no-daemon --stacktrace assembleDebug`. It does not install a separate Gradle distribution or generate a wrapper during CI. A successful run uploads the debug APK as an Actions artifact.

## Audio pipeline notes

- Each MediaCodec decoder coroutine is the sole producer for its deck's lock-free SPSC ring.
- The Oboe data callback is the sole consumer. It does not allocate, lock, log or call JNI.
- JNI receives a reused direct `ByteBuffer`; the previous `FloatArray` pin/copy path is removed.
- Decoder output supports PCM 16-bit, float and packed 24-bit. Channel conversion folds mono to stereo and downmixes multichannel layouts.
- A stateful 32-tap windowed-sinc FIR converts decoded PCM to 48 kHz. Its phase and history are retained between MediaCodec output buffers.
- The output bus has a stereo-linked 5 ms look-ahead limiter with instant attack and an 80 ms release.
- Ring-buffer underruns are counted in native code and periodically logged from the Kotlin control thread.
- Audio focus supports pause, duck and resume. Becoming-noisy pauses playback; audio-device changes request an Oboe stream restart. Oboe `onErrorAfterClose` also signals a dedicated recovery thread.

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
