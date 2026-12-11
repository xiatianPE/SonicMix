# SonicMix audio engine

The new PCM engine is the only production playback path. The previous `AudioEngine.cpp`, `AudioBridge.cpp`, `AudioEngine.h` and `NativeAudio.kt` implementation has been removed; decoder output is routed through `PlaybackAudioRouter` into the new native mixer and output backends.

## Runtime pipeline

`MediaCodecDeck` → per-deck lock-free SPSC PCM ring → `PrototypeMixer` → `PrototypeGainLimiter` → selected output backend.

- Each decoder coroutine is the sole producer for its deck ring. The native output callback is the consumer for Oboe and AAudio; AudioTrack uses a dedicated audio-priority pull worker.
- The ring clear operation uses a generation/acknowledgement handshake so stale decoder writes cannot repopulate a cleared deck.
- The mixer combines deck gain, automatic loudness normalization, route gain, master gain and global gain. Equal-power crossfade is used while both decks are active.
- The stereo-linked look-ahead limiter uses preallocated storage and configurable ceiling, knee, attack and release parameters. Its processing path does not allocate or lock.
- Decoder PCM is converted to stereo float, with mono fold-down and multichannel downmixing. The stateful windowed-sinc resampler targets the active output sample rate.

## Output backends

- **Oboe** is the default backend and is resolved only through the Maven Prefab dependency.
- **AAudio** uses the Android NDK system API and links the platform `aaudio` library.
- **AudioTrack** streams float stereo PCM from the same native renderer through a dedicated high-priority worker.
- If the selected AAudio or AudioTrack backend cannot start, the router attempts Oboe. No legacy-engine fallback exists.
- Output device selection is applied when the backend is opened. The router reports the effective backend, sample rate, output device, buffer, latency and underrun information where available.

## Recovery and lifecycle

`PlaybackAudioRouter` owns output lifecycle and recovery. A coroutine on `Dispatchers.IO` monitors failed or disconnected outputs and retries with exponential backoff from 200 ms to 2 s. After five consecutive failures the player reports `音频输出不可用 · 点击重试`, while background retries continue. A successful reopen resets the failure counter. Paused intent is retained across recovery.

The Oboe and AAudio real-time callbacks and the shared native renderer must remain free of JNI calls, locks, logging and heap allocation. The AudioTrack worker is outside those native callbacks and pulls PCM through the direct-buffer JNI bridge.

## CI and device validation

GitHub Actions runs `scripts/verify_audio_recovery.py` and the full build:

```bash
./gradlew --no-daemon --stacktrace assembleDebug assembleRelease bundleRelease
```

A passing CI run verifies source invariants and produces the Debug APK, Release APK and AAB. It does not replace physical-device audio validation. Verify the following on speaker, wired output and Bluetooth:

1. 44.1 kHz, 48 kHz, 96 kHz and 192 kHz+ FLAC playback for pitch, speed and stability.
2. Bluetooth and wired routing, reconnect/recovery, underruns and volume parity with other players.
3. Seek, pause/resume, pause-to-next, single-track repeat and AutoMix transitions without clicks or stale deck audio.
4. Output switching among Oboe, AAudio and AudioTrack, including the actual negotiated sample rate and device route.
5. Audio focus loss, duck, resume, background playback and route disconnection while paused and while playing.
6. Limiter behavior on high-peak material and automatic loudness normalization across quiet and loud tracks.

CI success alone does not certify these device-level behaviors.
