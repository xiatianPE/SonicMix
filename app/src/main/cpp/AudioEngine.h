#pragma once

#include <oboe/Oboe.h>
#include <array>
#include <atomic>
#include <algorithm>
#include <cmath>
#include <cstdint>
#include <memory>
#include <mutex>
#include <condition_variable>
#include <thread>
#include <string>

namespace sonicmix {
using RecoveryStateCallback = void (*)(int32_t state, int32_t consecutiveFailures);
constexpr int32_t kRecoveryStateRecovering = 0;
constexpr int32_t kRecoveryStateAvailable = 1;
constexpr int32_t kRecoveryStateUnavailable = 2;
constexpr uint32_t kCapacityFrames = 131072; // ~0.68 s at 192 kHz, ~2.7 s at 48 kHz
constexpr uint32_t kRingMask = kCapacityFrames - 1;
constexpr int kChannels = 2;
constexpr int kMaxLookaheadFrames = 512; // fixed RT-safe storage; 1.5 ms at 192 kHz is 288 frames

// One decoder coroutine is the sole producer; Oboe's callback is the sole
// consumer. The callback owns readPos; the decoder owns writePos.
// clearRequested is a hand-off: the callback advances readPos to writePos
// before allowing the next producer write. No callback locks or allocates.
class RingBuffer {
public:
    bool write(const float* src, uint32_t frames) noexcept;
    uint32_t read(float* dst, uint32_t frames) noexcept;
    // Returns true when a pending clear was applied (callback thread only).
    bool serviceClear() noexcept;
    uint32_t available() const noexcept {
        return writePos_.load(std::memory_order_acquire) - readPos_.load(std::memory_order_acquire);
    }
    void requestClear() noexcept {
        clearGeneration_.fetch_add(1, std::memory_order_release);
    }
    std::array<uint64_t, 3> stats() const noexcept {
        const uint32_t read = readPos_.load(std::memory_order_acquire);
        const uint32_t write = writePos_.load(std::memory_order_acquire);
        return {read, write, static_cast<uint32_t>(write - read)};
    }
    uint64_t underrunEvents() const noexcept {
        return underrunEvents_.load(std::memory_order_relaxed);
    }
    uint64_t underrunFrames() const noexcept {
        return underrunFrames_.load(std::memory_order_relaxed);
    }
private:
    alignas(64) std::array<float, kCapacityFrames * 2> samples_{};
    alignas(64) std::atomic<uint32_t> writePos_{0};
    alignas(64) std::atomic<uint32_t> readPos_{0};
    std::atomic<uint32_t> clearGeneration_{0};
    std::atomic<uint32_t> clearAck_{0};
    std::atomic<uint64_t> underrunFrames_{0};
    std::atomic<uint64_t> underrunEvents_{0};
};

class AudioEngine final : public oboe::AudioStreamDataCallback,
                          public oboe::AudioStreamErrorCallback {
public:
    AudioEngine();
    ~AudioEngine() override;

    bool start();
    void stop();
    bool restart();
    bool setOutputDeviceId(int32_t deviceId);
    bool push(int deck, const float* pcm, uint32_t frames);
    void setGain(int deck, float gain);
    void setNormalizationGain(int deck, float gain) noexcept;
    // Master gain is reserved for transient audio-focus ducking.
    void setMasterGain(float gain) noexcept {
        masterGain_.store(std::clamp(gain, 0.0f, 1.0f), std::memory_order_relaxed);
    }
    void setPaused(bool paused) noexcept {
        paused_.store(paused, std::memory_order_relaxed);
    }
    void clearDeck(int deck);
    uint64_t underrunFrames(int deck) const noexcept;
    uint64_t underrunEvents(int deck) const noexcept;
    float masterGain() const noexcept;
    bool isPaused() const noexcept;
    std::array<uint64_t, 3> deckStats(int deck) const noexcept;
    float gain(int deck) const noexcept;
    int32_t streamState() noexcept;
    int32_t xRunCount() noexcept;
    std::string describeStream() noexcept;
    void setRecoveryStateCallback(RecoveryStateCallback callback) noexcept {
        recoveryStateCallback_.store(callback, std::memory_order_release);
    }
    int64_t outputFrames() const noexcept { return outputFrames_.load(std::memory_order_relaxed); }
    int64_t outputLatencyFrames() noexcept;
    int32_t outputSampleRate() noexcept;
    int32_t outputDeviceId() const noexcept { return cachedOutputDeviceId_.load(std::memory_order_acquire); }
    void setOutputRouteGain(float gain) noexcept {
        outputRouteGain_.store(std::clamp(gain, 1.0f, 4.0f), std::memory_order_relaxed);
    }
    void setBluetoothOutput(bool enabled) noexcept;
    // Developer tuning (all lock-free; safe to call from any thread while playing).
    void setLimiterParams(float ceilingDb, float kneeDb, float attackMs, float releaseMs) noexcept {
        const float safeCeilingDb = std::isfinite(ceilingDb) ? std::clamp(ceilingDb, -6.0f, 0.0f) : -1.0f;
        limiterCeiling_.store(std::pow(10.0f, safeCeilingDb / 20.0f), std::memory_order_relaxed);
        limiterKneeDb_.store(std::clamp(kneeDb, 0.0f, 6.0f), std::memory_order_relaxed);
        (void) attackMs; // look-ahead peak prediction provides immediate attack; no attack slew.
        limiterReleaseMs_.store(std::isfinite(releaseMs) ? std::clamp(releaseMs, 50.0f, 120.0f) : 100.0f, std::memory_order_relaxed);
    }
    void setLimiterEnabled(bool enabled) noexcept { limiterEnabled_.store(enabled, std::memory_order_relaxed); }
    void setGlobalGainDb(float db) noexcept {
        globalGain_.store(std::pow(10.0f, std::clamp(db, -12.0f, 12.0f) / 20.0f), std::memory_order_relaxed);
    }
    void setPrimeMs(float ms) noexcept {
        primeMs_.store(std::clamp(ms, 0.0f, 1000.0f), std::memory_order_relaxed);
    }
    // Worst (lowest) limiter gain since the last call; dedicated to the developer screen.
    float takeLimiterMinGainForUi() noexcept {
        return limiterMinGainUi_.exchange(1.0f, std::memory_order_relaxed);
    }
    bool setOutputConfig(int32_t rate, int32_t format, bool exclusive, bool reopen);
    int32_t outputFormat() const noexcept { return cachedFormat_.load(std::memory_order_acquire); }
    int32_t configStatus() const noexcept { return configStatus_.load(std::memory_order_acquire); }

    oboe::DataCallbackResult onAudioReady(
        oboe::AudioStream*, void* audioData, int32_t numFrames) override;
    void onErrorAfterClose(oboe::AudioStream*, oboe::Result error) override;

private:
    bool openStreamLocked();
    void applyOutputBufferSizeLocked() noexcept;
    void recoveryLoop();
    void requestRecovery() noexcept;
    void notifyRecoveryState(int32_t state, int32_t failures) noexcept;
    void renderChunk(float* out, int numFrames, float outputRate) noexcept;
    void resetLimiter() noexcept;
    void convertToFormat(const float* src, uint8_t* dst, int samples, oboe::AudioFormat fmt) noexcept;

    std::shared_ptr<oboe::AudioStream> stream_;
    std::mutex streamMutex_; // control/recovery threads only; never the RT callback
    RingBuffer decks_[2];
    std::atomic<float> gains_[2]{1.0f, 0.0f};
    std::atomic<float> normalizationTargets_[2]{1.0f, 1.0f};
    // Callback-owned smoothed gains; targets are published atomically by control threads.
    float normalizationCurrent_[2]{1.0f, 1.0f};
    float normalizationRampTarget_[2]{1.0f, 1.0f};
    uint32_t normalizationRampRemaining_[2]{0, 0};
    std::atomic<float> masterGain_{1.0f};
    std::atomic<bool> paused_{false};
    // This is the user's expected-running intent, not the current stream state.
    // Only an explicit stop() clears it; failed opens must remain recoverable.
    std::atomic<bool> engineEnabled_{false};
    std::atomic<RecoveryStateCallback> recoveryStateCallback_{nullptr};
    std::atomic<int32_t> consecutiveRecoveryFailures_{0};
    std::atomic<int64_t> outputFrames_{0};
    std::atomic<int32_t> cachedSampleRate_{48000};
    std::atomic<int64_t> cachedLatencyFrames_{0};
    std::atomic<int32_t> outputDeviceId_{-1}; // Requested device id (or -1 for system default).
    std::atomic<int32_t> cachedOutputDeviceId_{-1}; // Actual device id reported by the opened Oboe stream.
    std::atomic<float> outputRouteGain_{1.0f};
    std::atomic<bool> bluetoothOutput_{false};
    // Requested output config: rate 0 = default (48 kHz); format 0=float 1=i16 2=i24 3=i32.
    std::atomic<int32_t> requestedRate_{0};
    std::atomic<int32_t> requestedFormat_{0};
    std::atomic<bool> requestedExclusive_{false};
    std::atomic<int32_t> configStatus_{0}; // 0 default, 1 native, 2 system-converted, 3 fell back
    std::atomic<int32_t> cachedFormat_{0};
    // Diagnostics written by the RT callback (relaxed atomics only).
    std::atomic<float> limiterMinGain_{1.0f};
    std::atomic<float> limiterMinGainUi_{1.0f};
    std::atomic<float> limiterCeiling_{0.89125094f}; // -1 dBFS
    std::atomic<float> limiterKneeDb_{0.4f};
    std::atomic<float> limiterReleaseMs_{100.0f};
    std::atomic<bool> limiterEnabled_{true};
    std::atomic<float> globalGain_{1.0f};
    std::atomic<float> primeMs_{150.0f};
    std::atomic<int32_t> maxCallbackFrames_{0};

    // Fixed storage for a stereo-linked look-ahead limiter. No callback heap use.
    std::array<float, (kMaxLookaheadFrames + 1) * 2> limiterDelay_{};
    uint32_t limiterRead_{0};
    uint32_t limiterWrite_{0};
    uint32_t limiterCount_{0};
    // Monotonic queue for the sliding stereo peak window; fixed storage keeps
    // the real-time callback allocation-free.
    std::array<float, kMaxLookaheadFrames + 1> limiterPeakValues_{};
    std::array<uint64_t, kMaxLookaheadFrames + 1> limiterPeakSequence_{};
    uint32_t lookahead_{72};
    oboe::AudioStream* limiterStream_{nullptr};
    int32_t limiterSampleRate_{0};
    int32_t limiterFormat_{-1};
    // Scratch + dither state for converting the float mix to an integer output format.
    std::array<float, 2048 * 2> floatScratch_{};
    uint32_t ditherState_{0x1234abcdu};
    uint32_t limiterPeakHead_{0};
    uint32_t limiterPeakCount_{0};
    uint64_t limiterInputFrames_{0};
    float limiterGain_{1.0f};
    float limiterAvgReduction_{0.0f}; // slow average of gain reduction; drives the auto-release
    // Callback-owned pre-buffering: after a deck is (re)started or sought, wait until the
    // decoder has queued enough PCM before reading, so track starts do not stutter or
    // register as underruns while MediaCodec/the resampler spin up.
    bool deckPrimed_[2]{false, false};
    uint32_t deckPrimeWait_[2]{0, 0};
    // Callback-owned state: discard delayed PCM while paused and de-click resume.
    bool wasPaused_{true};
    uint32_t resumeRampRemaining_{0};
    uint32_t resumeRampTotalFrames_{0};

    std::atomic<bool> recoveryRequested_{false};
    std::atomic<bool> shuttingDown_{false};
    std::mutex recoveryMutex_;
    std::condition_variable recoveryCv_;
    std::thread recoveryThread_;
};
} // namespace sonicmix
