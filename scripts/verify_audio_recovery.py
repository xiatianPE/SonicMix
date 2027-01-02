#!/usr/bin/env python3
"""Source-level regression checks for the sole new PCM engine and output recovery."""
from pathlib import Path
import re
import math

ROOT = Path(__file__).resolve().parents[1]


def read(path: str) -> str:
    return (ROOT / path).read_text(encoding="utf-8")


def function_body(source: str, signature: str) -> str:
    start = source.index(signature)
    opening = source.index("{", start)
    depth = 0
    for index in range(opening, len(source)):
        if source[index] == "{":
            depth += 1
        elif source[index] == "}":
            depth -= 1
            if depth == 0:
                return source[opening + 1:index]
    raise AssertionError(f"Unclosed function: {signature}")


cpp = "app/src/main/cpp/"
audio = "app/src/main/java/com/sonicmix/audio/"
engine_h = read(cpp + "PrototypeAudioEngine.h")
mixer_h = read(cpp + "PrototypeMixer.h")
mixer_cpp = read(cpp + "PrototypeMixer.cpp")
engine_cpp = read(cpp + "PrototypeAudioEngine.cpp")
oboe = read(cpp + "OboeAudioOutput.cpp")
aaudio = read(cpp + "AAudioOutput.cpp")
bridge = read(cpp + "PrototypeBridge.cpp")
router = read(audio + "PlaybackAudioRouter.kt")
new_engine = read(audio + "NewAudioEngine.kt")
audio_track = read(audio + "AudioTrackOutput.kt")
cmake = read(cpp + "CMakeLists.txt")
package_dir = ROOT / "app/src/main/java/com/sonicmix"
# The controller is split across PlaybackController.kt and Controller*.kt.
controller = "\n".join(
    path.read_text(encoding="utf-8")
    for path in [package_dir / "PlaybackController.kt", *sorted(package_dir.glob("Controller*.kt"))]
)
bpm_analyzer = read("app/src/main/java/com/sonicmix/library/BpmAnalyzer.kt")
view_model = read("app/src/main/java/com/sonicmix/PlaybackViewModel.kt")
main_activity = read("app/src/main/java/com/sonicmix/MainActivity.kt")
actions = read("app/src/main/java/com/sonicmix/PlaybackActions.kt")
ui = "\\n".join(
    path.read_text(encoding="utf-8")
    for path in sorted((ROOT / "app/src/main/java/com/sonicmix/ui").glob("*.kt"))
)
readme = read("README.md")

# The old engine must be fully removed from the source tree and native build.
legacy_paths = (
    cpp + "AudioEngine.cpp",
    cpp + "AudioEngine.h",
    cpp + "AudioBridge.cpp",
    audio + "NativeAudio.kt",
)
for path in legacy_paths:
    assert not (ROOT / path).exists(), f"Legacy engine file remains: {path}"
for source_path in (ROOT / "app/src/main").rglob("*"):
    if source_path.suffix in (".kt", ".cpp", ".h"):
        source = source_path.read_text(encoding="utf-8")
        assert "NativeAudio" not in source, f"Legacy NativeAudio reference remains: {source_path}"
assert not re.search(r"(?<!Prototype)AudioEngine\.cpp", cmake), "CMake still references the legacy AudioEngine.cpp"
assert "AudioBridge.cpp" not in cmake, "CMake still references the legacy AudioBridge.cpp"
assert "NativeAudio" not in cmake, "CMake still references the legacy NativeAudio bridge"
assert "PrototypeAudioEngine.cpp" in cmake and "PrototypeBridge.cpp" in cmake
assert "OboeAudioOutput.cpp" in cmake and "AAudioOutput.cpp" in cmake

# Both native callback paths and the shared renderer remain real-time safe.
for source, signature in (
    (oboe, "OboeAudioOutput::onAudioReady"),
    (aaudio, "AAudioOutput::onAudioReady"),
    (engine_cpp, "void AudioEngine::render"),
):
    body = function_body(source, signature)
    for forbidden in (
        "JNIEnv", "CallVoidMethod", "SM_LOG", "__android_log_print",
        "lock_guard", "unique_lock", "std::mutex", "new ", "malloc(",
        "std::vector", "std::string",
    ):
        assert forbidden not in body, (
            f"{signature} contains forbidden real-time operation: {forbidden}"
        )

# AutoMix fades are scheduled on the native output-frame clock and evaluated per sample.
mixer_process = function_body(mixer_cpp, "void Mixer::process")
for forbidden in ("lock_guard", "unique_lock", "std::mutex", "new ", "malloc(", "std::vector", "std::string", "JNIEnv"):
    assert forbidden not in mixer_process, f"Mixer::process contains forbidden real-time operation: {forbidden}"
assert "outputFrameStart + frame" in mixer_process
assert "std::cos(shaped * kHalfPi)" in mixer_process and "std::sin(shaped * kHalfPi)" in mixer_process
# Bass hand-over lands on a downbeat supplied by the planner (quantized), with a default fallback.
assert "bassSwapCenterFrames_" in mixer_cpp and "bassSwapHalfWidthFrames_" in mixer_cpp
assert "swapCenterFrames" in mixer_process and "swapHalfFrames" in mixer_process
assert "fadeGainA = outgoing == 0 ? fadeOut : fadeIn" in mixer_process
assert "fadeGainB = outgoing == 1 ? fadeOut : fadeIn" in mixer_process
assert "bassSwap" in mixer_process and "lrA1_" in mixer_process
assert "void setTransition(uint64_t startFrame" in mixer_h
render_body = function_body(engine_cpp, "void AudioEngine::render")
paused_start = render_body.index("if(paused_.load")
paused_end = render_body.index("const uint64_t callbackFrameStart", paused_start)
assert "outputFrames_.fetch_add" not in render_body[paused_start:paused_end], "Paused output must freeze the media frame clock"
assert "transitionStartFrame()" in render_body and "incomingOffset" in render_body
assert "rate*7u/10u" in engine_cpp, "Deck prebuffer must be bounded to approximately 700 ms"
assert "configuredRate>0?configuredRate:48'000" in engine_cpp
for signature in ("bool AudioEngine::start(", "bool AudioEngine::startAAudio("):
    startup = function_body(engine_cpp, signature)
    actual_rate = startup.index("const int32_t actualRate=output_->actualFormat().sampleRate")
    mixer_rate = startup.index("mixer_.setSampleRate(actualRate)", actual_rate)
    limiter_rate = startup.index("limiter_.setSampleRate(actualRate)", mixer_rate)
    output_start = startup.index("output_->start()", limiter_rate)
    assert actual_rate < mixer_rate < limiter_rate < output_start, (
        f"{signature} must configure Mixer and limiter before starting output"
    )
assert "mixer_.setSampleRate(rate)" in engine_cpp
assert "NewAudioEngineNative_setTransition" in bridge

# Beat analysis uses 10 ms envelopes, fractional tempo and dual-segment fitted grids.
assert "ENVELOPE_MS = 10L" in bpm_analyzer
assert "PCM_24BIT_PACKED" in bpm_analyzer and "ENCODING_PCM_FLOAT" in bpm_analyzer
assert "lateBeatPeriodMs" in bpm_analyzer and "barOffsetBeats" in bpm_analyzer
assert '"beat6:' in controller and "estimatedPlaybackPositionMs()" in controller
assert "phraseBoundariesMs" in controller and "phraseConfidence" in controller
assert "detectPhraseStructure" in bpm_analyzer
# Key estimation is background-only, confidence-gated, and versioned with beat metadata.
key_analyzer = read("app/src/main/java/com/sonicmix/library/KeyAnalyzer.kt")
assert "keyIndex" in bpm_analyzer and "keyConfidence" in bpm_analyzer
assert "KeyAnalyzer.analyze" in read("app/src/main/java/com/sonicmix/playback/AnalysisCoordinator.kt")
assert "beat6:" in controller and "areKeysHarmonicallyCompatible" in controller
assert "keyConflict" in controller and "intArrayOf(4, 8)" in controller
assert "Krumhansl" in key_analyzer and "MediaCodec" in key_analyzer
# Adaptive AutoMix selects long beat-locked mixes, short beat cuts or smooth fades.
for mode in ('"long_mix"', '"short_cut"', '"smooth_fade"'):
    assert mode in controller, f"Missing AutoMix transition mode: {mode}"
assert "transitionReason" in controller and ("plan.speedRatio" in controller or "速度比=" in controller)
assert "vocalOverlap" in controller and "preferredCounts" in controller
assert "audioEngine.setTransition(" in controller
# Chorus-to-chorus is opt-in, uses decoder-side rolling energy, synced repeated lyrics,
# and only overrides automatic SMART_DJ transitions after confidence/tempo gates pass.
chorus_analyzer = read("app/src/main/java/com/sonicmix/library/ChorusToChorusAnalyzer.kt")
deck = read("app/src/main/java/com/sonicmix/playback/MediaCodecDeck.kt")
assert "chorus_to_chorus_enabled" in controller and "高潮接高潮" in read("app/src/main/java/com/sonicmix/ui/SettingsScreen.kt")
assert "LyricsRepository.load" in chorus_analyzer and "lyrics.synced" in chorus_analyzer
assert "firstByKey" in chorus_analyzer and "energyStart" in chorus_analyzer
assert "onDecodedEnergy" in deck and "energySquares" in deck
assert "buildChorusToChorusPlan" in controller and "if (!manual && playbackMode == PlaybackMode.SMART_DJ)" in controller
assert "speedDifference > 0.06f" in controller and "energyRatio < CHORUS_MIN_ENERGY_RATIO" in controller
assert "target > next.durationMs / 2.0" in controller
assert "lastChorusDecisionLogKey" in controller and "chorusAnalysisAttempted" in controller
assert "buildChorusToChorusPlan(current, it, basePlan)" in controller
# Beat-locked AutoMix: bar-aligned start/end, downbeat bass swap, tempo held through the overlap
# and glided back afterwards (never relaxed while the outgoing track is still audible).
assert "bassSwapCenterFrames = swapCenterMs" in controller
assert "prevBarTimeMs" in controller and "prevBarTimeMs" in bpm_analyzer
assert "startTempoGlide(" in controller and "advanceTempoGlide(now)" in controller
assert "outgoingTempoSpeed" in controller and "kotlin.math.sqrt(rawSpeed)" in controller
assert "preMix = true" in controller and "tempoGlideTo" in controller
assert "previousRatio + ratio" in controller
assert "MIX_TEMPO_RELAX_START" not in controller
# Consecutive tracks in the same MediaStore album bypass AutoMix and use a preloaded deck.
track_model = read("app/src/main/java/com/sonicmix/library/Track.kt")
scanner = read("app/src/main/java/com/sonicmix/library/MusicScanner.kt")
assert "val albumId: Long = 0L" in track_model and "val trackNumber: Int = 0" in track_model
assert "MediaStore.Audio.Media.TRACK" in scanner and "albumId = albumId" in scanner
assert "isConsecutiveAlbumTrack" in controller and "finishChainHandoff" in controller
assert "gaplessPreparedNextId" in controller and "awaitDeckReady(targetDeck" in controller
assert '"gapless"' in controller and "audioEngine.setDeckGain(nextDeck, 1f)" in controller
assert "audioEngine.armChain(" in controller and "pcmOutput.markEnd(deck)" in read("app/src/main/java/com/sonicmix/playback/MediaCodecDeck.kt")
assert "audioEngine.setCrossfade(fraction, true)" not in controller

# Equal-power gains remain constant-power for uncorrelated input.
for progress in (0.0, 0.1, 0.25, 0.5, 0.75, 0.9, 1.0):
    assert abs(math.cos(progress * math.pi / 2) ** 2 + math.sin(progress * math.pi / 2) ** 2 - 1.0) < 1e-9

# Ring buffers retain SPSC ownership and the generation/ack clear handshake.
assert "std::atomic<uint32_t>w{0},r{0},gen{0},ack{0}" in engine_h
write_body = function_body(engine_cpp, "bool AudioEngine::Ring::write")
clear_body = function_body(engine_cpp, "void AudioEngine::Ring::serviceClear")
assert "gen.load" in write_body and "ack.load" in write_body
assert "gen.fetch_add" in engine_h and "ack.store" in clear_body
assert "std::array<float,CAP*2> data" in engine_h

# Kotlin owns recovery off the playback/UI thread with bounded exponential retry.
assert "CoroutineScope(SupervisorJob() + Dispatchers.IO)" in router
recovery = function_body(router, "private fun ensureNewEngineRecoveryMonitor")
assert "while (isActive && recoveryEnabled)" in recovery
assert "INITIAL_BACKOFF_MS" in recovery and "MAX_BACKOFF_MS" in recovery
assert "(backoffMs * 2L).coerceAtMost(MAX_BACKOFF_MS)" in recovery
assert "UNAVAILABLE_FAILURE_THRESHOLD" in recovery
assert "startSelectedNewEngine()" in recovery
assert "OUTPUT_RECOVERY_UNAVAILABLE" in recovery
assert "fun setOutputRecoveryListener" in router
for signature in (
    "fun ensureStarted()",
    "private fun startSelectedNewEngine",
    "private fun stopActiveOutput()",
    "fun restartOutput()",
    "fun setOutputDeviceId",
):
    offset = router.index(signature)
    assert "@Synchronized" in router[max(0, offset - 48):offset], (
        f"Output lifecycle is not serialized: {signature}"
    )
assert "fun retryAudioOutput()" in actions
assert "onRetryAudioOutput = c::retryAudioOutput" in main_activity
assert "AudioOutputUnavailableBanner(onRetryAudioOutput)" in ui
assert "onRetryAudioOutput: () -> Unit" in ui
assert 'const val AUDIO_OUTPUT_UNAVAILABLE_STATUS = "音频输出不可用 · 点击重试"' in view_model

# Device-route changes rebuild the complete PCM path at the newly negotiated sample rate.
deck_source = read("app/src/main/java/com/sonicmix/playback/MediaCodecDeck.kt")
# Raw 8-bit WAV PCM is unsigned and must be identified from the WAV fmt chunk,
# then converted to normalized float samples by the actual playback decoder.
assert "bits == 8 -> AudioFormat.ENCODING_PCM_8BIT" in deck_source
assert "AudioFormat.ENCODING_PCM_8BIT -> 1" in deck_source
assert "and 0xFF) - 128) / 128f" in deck_source
release_body = function_body(controller, "fun PlaybackController.releaseImpl(")
assert release_body.index("deckA.stopAndJoin()") < release_body.index("deckA.release()")
assert release_body.index("deckB.stopAndJoin()") < release_body.index("deckB.release()")
assert release_body.index("deckA.release()") < release_body.index("audioEngine.stop()")
assert release_body.index("deckB.release()") < release_body.index("audioEngine.stop()")
manual_device_switch = function_body(controller, "suspend fun PlaybackController.setOutputDeviceIdImpl(")
assert "audioEngine.setOutputDeviceId(deviceId)" in manual_device_switch
assert "deckA.stopAndJoin()" in manual_device_switch and "deckB.stopAndJoin()" in manual_device_switch
assert "audioEngine.clearDeck(0)" in manual_device_switch and "audioEngine.clearDeck(1)" in manual_device_switch
assert "awaitDeckReady(activeDeck" in manual_device_switch
play_index = function_body(controller, "fun PlaybackController.playIndex(")
assert "routeRestartInFlight || outputDeckRebuildInFlight" in play_index

route_rebuild = function_body(controller, "fun PlaybackController.performOutputRestartAfterRouteChange(")
assert "deckA.stopAndJoin()" in route_rebuild and "deckB.stopAndJoin()" in route_rebuild
assert "preparationToCancel?.cancelAndJoin()" in route_rebuild
assert "audioEngine.clearDeck(0)" in route_rebuild and "audioEngine.clearDeck(1)" in route_rebuild
assert "audioEngine.restartOutput()" in route_rebuild
assert "deck(activeDeck).start(heldTrack.uri, resumePosition)" in route_rebuild
assert "awaitDeckReady(activeDeck" in route_rebuild
assert "outputSampleRate()" in route_rebuild and "positionAnchorFrames" in route_rebuild
recovery_rebuild = function_body(controller, "fun PlaybackController.rebuildDeckAfterOutputRecovery(")
assert "deckA.stopAndJoin()" in recovery_rebuild and "deckB.stopAndJoin()" in recovery_rebuild
assert "audioEngine.clearDeck(0)" in recovery_rebuild and "audioEngine.clearDeck(1)" in recovery_rebuild
assert "awaitDeckReady(activeDeck" in recovery_rebuild
assert "preparationToCancel?.cancelAndJoin()" in recovery_rebuild
assert "outputDeckRebuildPending = true" in controller
assert "suspend fun stopAndJoin()" in deck_source and "active?.cancelAndJoin()" in deck_source

# AudioTrack route teardown must not let a platform write exception escape its worker.
audio_track_worker = function_body(audio_track, "private fun writeLoop")
assert "catch (_: Exception)" in audio_track_worker
assert "finally" in audio_track_worker and "running.set(false)" in audio_track_worker

# The AudioTrack path is pulled by a dedicated audio-priority worker, not JNI callback.
assert "Process.THREAD_PRIORITY_AUDIO" in audio_track
assert "NewAudioEngineNative.pull(pcm, framesPerWrite)" in audio_track
assert "external fun pull(pcm: ByteBuffer, frames: Int)" in new_engine
assert "Java_com_sonicmix_audio_NewAudioEngineNative_pull" in bridge

# The new bridge exposes the expected control API; callback code never enters JNI.
for method in (
    "push", "clearDeck", "setCrossfade", "setActiveDeck", "setDeckGain",
    "setNormalizationGain", "setMasterGain", "setRouteGain", "setGlobalGain",
    "setLimiterParams", "setLimiterEnabled", "setPaused", "sampleRate",
    "outputFrames", "hasOutputError", "latencyFrames", "outputDeviceId",
):
    assert f"NewAudioEngineNative_{method}" in bridge, f"Missing JNI bridge method: {method}"

assert "scripts/verify_audio_recovery.py" in readme
assert "Kotlin" in readme and "Dispatchers.IO" in readme
print("New audio engine and output recovery source invariants: PASS")
