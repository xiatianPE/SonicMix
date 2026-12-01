# SonicMix 0.2 — Dual Deck playback foundation

## What this build contains
- Android API 29+ project scaffold.
- Local audio library query through MediaStore.
- Android MediaExtractor + MediaCodec decoding.
- Two independent decoder workers (Deck A / Deck B).
- PCM16 to float stereo conversion and linear resampling to 48 kHz.
- Oboe low-latency output stream with two native ring buffers.
- Basic play, pause, stop and per-deck gain JNI controls.

## Supported input formats
MP3, FLAC, WAV, AAC and M4A are supported when the Android device has a compatible platform extractor/decoder. Codec availability can vary by device and by the exact AAC/container variant.

## Build requirements
- Android Studio with JDK 17
- Android SDK Platform 35
- Android NDK 27.2.12479018 and CMake 3.22.1
- Internet access for Gradle and the Oboe Prefab dependency

Open the project folder in Android Studio and let Gradle sync. Build and run on a physical Android device.

## First test
1. Grant media access.
2. Select a song in the list.
3. Tap \`Load A\`.
4. Select a different song.
5. Tap \`Load B\`.
6. Deck A is initially audible; Deck B is decoded at zero gain.
7. The current screen is a technical test harness, not the final Apple Music-style UI.

## Important limitations in this milestone
- No automatic crossfade yet.
- No BPM / key / phrase analysis yet.
- No time stretching yet.
- The current PCM converter assumes 16-bit PCM output from MediaCodec. Some codecs/devices can produce other PCM encodings; add output-format handling before claiming universal decoder coverage.
- The native output is fixed at 48 kHz. A simple linear resampler is used; production audio should use a higher-quality polyphase resampler.
- The sample uses JNI float arrays for clarity. A production build should move PCM transfer to preallocated direct buffers or native decoding to reduce copying and GC pressure.
- The current limiter is only a hard sample clamp, not a look-ahead limiter.
- Device disconnect/reopen recovery and audio focus are not yet implemented.

This is an early engineering baseline for the next development iteration, not a finished AutoMix player. Compilation and real-device behavior still need verification.

## GitHub Actions cloud build
The workflow at \`.github/workflows/android.yml\` builds a debug APK on pushes and pull requests to \`main\`, and supports manual runs through **Actions → Android CI → Run workflow**.

The workflow installs JDK 17, Gradle 8.9, Android SDK 35, NDK 27.2.12479018 and CMake 3.22.1. The resulting APK is uploaded as a workflow artifact named \`SonicMix-debug-<commit>\`.

To download it: open the repository's **Actions** tab, select a successful **Android CI** run, then download the \`SonicMix-debug-...\` artifact.
