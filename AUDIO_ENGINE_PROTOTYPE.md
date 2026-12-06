# New audio engine prototype

This branch adds an isolated prototype. The existing `AudioEngine`, `AudioBridge`, `NativeAudio`, and `PlaybackController` remain the default playback path and are not replaced.

## Architecture

`MediaCodecDeck` → per-Deck SPSC PCM ring → `PrototypeMixer` → `PrototypeGainLimiter` → Oboe float output.

- `PrototypeMixer` owns the equal-power crossfade. When crossfade is inactive, the selected Deck is passed at exactly 1.0x.
- `PrototypeGainLimiter` is a separate module. It does not reduce normal samples; only values with magnitude greater than 1.0 are clipped to the 0 dBFS boundary. Trigger count and maximum attenuation are reported.
- Loudness normalization, route gain, master attenuation and headroom are not applied by this prototype.
- The prototype uses Oboe from the existing Maven Prefab dependency; no new native dependency or submodule is added.
- `NewAudioEngineSession` is a debug harness only. It does not change the production controller.

## Debug playback

Create and start the prototype session, then supply the same library URI to either Deck:

```kotlin
val session = NewAudioEngineSession(context)
check(session.start())
session.playAndPrime(0, trackUri)
session.crossfadeTo(nextTrackUri, durationMs = 4000)
session.seek(30_000L)
session.logDiagnostics()
```

The incoming Deck must queue at least 150 ms of PCM before crossfade starts (up to a 3 s wait); otherwise the transition is cancelled and logged. Seeking also waits for the Deck to refill before returning. The inactive Deck's pending ring-buffer clear is serviced by the Oboe callback without consuming its PCM, so decoder writes can prime that Deck before the fade.

## AudioTrack reference comparison

First open the prototype output once to read the device's negotiated rate, then stop it:

```kotlin
val rateProbe = NewAudioEngine()
check(rateProbe.start())
val rate = rateProbe.sampleRate
rateProbe.stop()
```

Run the same URI separately through the same `MediaCodecDeck` decoder/resampler and the AudioTrack PCM sink:

```kotlin
suspend fun runReference(trackUri: Uri, trackDurationMs: Long) {
    val reference = AudioTrackReferencePlayer(rate)
    val deck = MediaCodecDeck(context, 0, pcmOutput = reference) { error ->
        if (error != null) AppLog.w("AudioTrackReference", error)
    }
    deck.start(trackUri)
    delay(trackDurationMs) // use the selected track's known duration
    deck.stop()
    deck.release()
    reference.close()
}
```

This reference uses `AudioTrack` in streaming mode with float stereo PCM and no software gain. Keep the device route and Android media volume unchanged between the AudioTrack and Oboe runs. After the AudioTrack run completes, play the same URI through `NewAudioEngineSession` and call `logDiagnostics()`. The log reports RMS/peak in dBFS and the difference from the most recently closed AudioTrack reference run.

For a fair comparison, use the same decoded track, seek position, channel layout and resampling output rate. Run each test on speaker, wired headset and Bluetooth headset. Test 44.1 kHz FLAC, 192 kHz FLAC, a high-loudness pop track and a low-loudness classical track. The ±0.5 dB target and route parity must be confirmed on physical devices; this code change cannot establish those measurements by itself.

## Diagnostics

- Oboe negotiated sample rate, float/32-bit output, frames-per-burst and buffer size
- Oboe xRun count and per-Deck ring underrun frames
- Decode-thread PCM push worker cost (AppLog tag `NewAudioEngineDecode`)
- Output RMS and peak (dBFS), limiter trigger count and maximum attenuation
- AudioTrack-vs-Oboe RMS/peak deltas after both runs

No build, preview or device test was run for this change, as requested.
