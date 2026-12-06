#include "AudioEngine.h"

#include <android/log.h>
#include <cmath>
#include <chrono>
#include <thread>
#include <cstring>

#define SM_TAG "SonicMixAudio"
#define SM_LOGE(...) __android_log_print(ANDROID_LOG_ERROR, SM_TAG, __VA_ARGS__)
#define SM_LOGW(...) __android_log_print(ANDROID_LOG_WARN, SM_TAG, __VA_ARGS__)

namespace sonicmix {
namespace {
constexpr float kDefaultLimiterCeilingLinear = 0.89125094f; // -1.0 dBFS
constexpr float kLimiterLookaheadMs = 1.5f;
} // namespace
namespace {
// Last-resort safety stage that replaces the hard clamp. Identity below 0.95; above that a smooth
// tanh knee (slope 1 at the join) that approaches, and never exceeds, 1.0. It only ever touches rare
// overshoots (crossfade sums, resampler inter-sample peaks, limiter attack overshoot), so those
// sound like mild saturation instead of the harsh click of a hard clip.
inline float softSafetyClip(float x, float ceiling) noexcept {
    if (!std::isfinite(x)) return 0.0f;
    const float safeCeiling = std::isfinite(ceiling) ? std::clamp(ceiling, 0.01f, 1.0f) : kDefaultLimiterCeilingLinear;
    const float start = safeCeiling * 0.999f;
    const float range = std::max(safeCeiling - start, 1.0e-5f);
    const float ax = std::fabs(x);
    if (ax <= start) return x;
    const float y = start + range * std::tanh((ax - start) / range);
    return x < 0.0f ? -y : y;
}

// Safety limiter, modelled on what streaming/OS players do: a look-ahead peak limiter with a
// ceiling (default -1 dBFS, EBU R128 / AES TD1008 guidance), a narrow soft knee and a fast
// release. All parameters are runtime-tunable from the developer screen (see AudioEngine.h);
// loudness itself is handled upstream by loudness normalization.
}

bool RingBuffer::write(const float* src, uint32_t frames) noexcept {
    if (!src || frames == 0 || frames > kCapacityFrames) return false;
    const uint32_t generation = clearGeneration_.load(std::memory_order_acquire);
    if (generation != clearAck_.load(std::memory_order_acquire)) return false;

    const uint32_t write = writePos_.load(std::memory_order_relaxed);
    const uint32_t read = readPos_.load(std::memory_order_acquire);
    const uint32_t used = write - read;
    if (frames > kCapacityFrames - used) return false;

    const uint32_t sampleIndex = (write & kRingMask) * 2u;
    const uint32_t sampleCount = frames * 2u;
    const uint32_t firstCount = std::min(sampleCount, kCapacityFrames * 2u - sampleIndex);
    std::memcpy(samples_.data() + sampleIndex, src, firstCount * sizeof(float));
    if (firstCount < sampleCount) {
        std::memcpy(samples_.data(), src + firstCount,
                    (sampleCount - firstCount) * sizeof(float));
    }

    // A clear can race the copy. Never publish a block from an old generation.
    if (clearGeneration_.load(std::memory_order_acquire) != generation) return false;
    writePos_.store(write + frames, std::memory_order_release);
    // If clear raced the publish, request another callback-side discard.
    if (clearGeneration_.load(std::memory_order_acquire) != generation) {
        clearGeneration_.fetch_add(1, std::memory_order_release);
        return false;
    }
    return true;
}

bool RingBuffer::serviceClear() noexcept {
    // Only the Oboe callback advances readPos_. Generation counters prevent
    // a clear request racing a producer publish from exposing stale PCM.
    const uint32_t generation = clearGeneration_.load(std::memory_order_acquire);
    if (generation != clearAck_.load(std::memory_order_relaxed)) {
        const uint32_t write = writePos_.load(std::memory_order_acquire);
        readPos_.store(write, std::memory_order_release);
        clearAck_.store(generation, std::memory_order_release);
        return true;
    }
    return false;
}

uint32_t RingBuffer::read(float* dst, uint32_t frames) noexcept {
    serviceClear();
    const uint32_t read = readPos_.load(std::memory_order_relaxed);
    const uint32_t write = writePos_.load(std::memory_order_acquire);
    const uint32_t available = write - read;
    const uint32_t count = std::min(frames, available);

    const uint32_t sampleIndex = (read & kRingMask) * 2u;
    const uint32_t sampleCount = count * 2u;
    const uint32_t firstCount = std::min(sampleCount, kCapacityFrames * 2u - sampleIndex);
    std::memcpy(dst, samples_.data() + sampleIndex, firstCount * sizeof(float));
    if (firstCount < sampleCount) {
        std::memcpy(dst + firstCount, samples_.data(),
                    (sampleCount - firstCount) * sizeof(float));
    }
    if (count < frames) {
        std::fill(dst + count * 2u, dst + frames * 2u, 0.0f);
        underrunFrames_.fetch_add(frames - count, std::memory_order_relaxed);
        underrunEvents_.fetch_add(1, std::memory_order_relaxed);
    }
    readPos_.store(read + count, std::memory_order_release);
    return count;
}

AudioEngine::AudioEngine()
    : recoveryThread_(&AudioEngine::recoveryLoop, this) {}

AudioEngine::~AudioEngine() {
    shuttingDown_.store(true, std::memory_order_release);
    recoveryCv_.notify_one();
    if (recoveryThread_.joinable()) recoveryThread_.join();
    stop();
}

void AudioEngine::applyOutputBufferSizeLocked() noexcept {
    if (!stream_) return;
    const int32_t burstFrames = stream_->getFramesPerBurst();
    const int32_t capacityFrames = stream_->getBufferCapacityInFrames();
    if (burstFrames <= 0 || capacityFrames <= 0) return;

    const int32_t burstCount =
        bluetoothOutput_.load(std::memory_order_acquire) ? 16 : 4;
    const int32_t requestedFrames = static_cast<int32_t>(
        std::min<int64_t>(static_cast<int64_t>(burstFrames) * burstCount,
                          capacityFrames));
    const auto result = stream_->setBufferSizeInFrames(requestedFrames);
    if (!result) {
        SM_LOGW("Unable to set %d-burst output buffer: %s",
                burstCount, oboe::convertToText(result.error()));
    }
}

void AudioEngine::setBluetoothOutput(bool enabled) noexcept {
    const bool changed = bluetoothOutput_.exchange(enabled, std::memory_order_acq_rel) != enabled;
    std::lock_guard<std::mutex> lock(streamMutex_);
    // Performance mode can only be chosen when a stream is opened, so reopen once
    // when the route class flips (speaker <-> Bluetooth). Never from the RT callback.
    if (changed && engineEnabled_.load(std::memory_order_acquire) && stream_) {
        stream_->requestStop();
        stream_->close();
        stream_.reset();
        cachedOutputDeviceId_.store(-1, std::memory_order_release);
        cachedSampleRate_.store(48000, std::memory_order_release);
        cachedLatencyFrames_.store(0, std::memory_order_release);
        if (!openStreamLocked()) requestRecovery();
        return;
    }
    applyOutputBufferSizeLocked();
}

bool AudioEngine::setOutputConfig(int32_t rate, int32_t format, bool exclusive, bool reopen) {
    std::lock_guard<std::mutex> lock(streamMutex_);
    requestedRate_.store(rate > 0 ? rate : 0, std::memory_order_release);
    requestedFormat_.store(std::clamp(format, 0, 3), std::memory_order_release);
    requestedExclusive_.store(exclusive, std::memory_order_release);
    if (!reopen || !engineEnabled_.load(std::memory_order_acquire)) return true;
    if (stream_) {
        stream_->requestStop();
        stream_->close();
        stream_.reset();
        cachedOutputDeviceId_.store(-1, std::memory_order_release);
        cachedSampleRate_.store(48000, std::memory_order_release);
        cachedLatencyFrames_.store(0, std::memory_order_release);
    }
    if (openStreamLocked()) {
        consecutiveRecoveryFailures_.store(0, std::memory_order_release);
        return true;
    }
    requestRecovery();
    return false;
}

bool AudioEngine::openStreamLocked() {
    if (stream_) {
        const auto state = stream_->getState();
        if (state == oboe::StreamState::Starting || state == oboe::StreamState::Started) {
            return true;
        }
        stream_->close();
        stream_.reset();
        cachedOutputDeviceId_.store(-1, std::memory_order_release);
        cachedSampleRate_.store(48000, std::memory_order_release);
        cachedLatencyFrames_.store(0, std::memory_order_release);
    }
    struct Attempt { int32_t rate; oboe::AudioFormat fmt; oboe::SharingMode sharing; bool allowConversion; int32_t status; };
    const int32_t reqRate = requestedRate_.load(std::memory_order_acquire);
    const int32_t reqFmt = requestedFormat_.load(std::memory_order_acquire);
    const bool reqExclusive = requestedExclusive_.load(std::memory_order_acquire);
    const bool customConfig = reqRate > 0 || reqFmt != 0 || reqExclusive;
    const oboe::AudioFormat wantedFormat =
        reqFmt == 1 ? oboe::AudioFormat::I16 :
        reqFmt == 2 ? oboe::AudioFormat::I24 :
        reqFmt == 3 ? oboe::AudioFormat::I32 : oboe::AudioFormat::Float;
    const int32_t wantedRate = reqRate > 0 ? reqRate : 48000;
    Attempt attempts[3];
    int attemptCount = 0;
    if (customConfig) {
        // 1) exactly what was asked for, no silent conversion (native if the route allows it)
        attempts[attemptCount++] = {wantedRate, wantedFormat,
            reqExclusive ? oboe::SharingMode::Exclusive : oboe::SharingMode::Shared, false, 1};
        // 2) same rate/format but let the system convert
        attempts[attemptCount++] = {wantedRate, wantedFormat, oboe::SharingMode::Shared, true, 2};
    }
    // 3) safe default
    attempts[attemptCount++] = {48000, oboe::AudioFormat::Float, oboe::SharingMode::Shared, true, customConfig ? 3 : 0};

    oboe::Result result = oboe::Result::ErrorInternal;
    for (int i = 0; i < attemptCount; ++i) {
        const Attempt& at = attempts[i];
        oboe::AudioStreamBuilder builder;
        builder.setDirection(oboe::Direction::Output)
            ->setPerformanceMode(bluetoothOutput_.load(std::memory_order_acquire)
                                     ? oboe::PerformanceMode::None
                                     : oboe::PerformanceMode::LowLatency)
            ->setSharingMode(at.sharing)
            ->setUsage(oboe::Usage::Media)
            ->setContentType(oboe::ContentType::Music)
            ->setFormat(at.fmt)
            ->setChannelCount(kChannels)
            ->setSampleRate(at.rate)
            ->setFormatConversionAllowed(at.allowConversion)
            ->setChannelConversionAllowed(true)
            ->setDataCallback(this)
            ->setErrorCallback(this);
        if (at.allowConversion) {
            builder.setSampleRateConversionQuality(oboe::SampleRateConversionQuality::Medium);
        }
        const int32_t deviceId = outputDeviceId_.load(std::memory_order_acquire);
        if (deviceId >= 0) builder.setDeviceId(deviceId);
        result = builder.openStream(stream_);
        if (result == oboe::Result::OK && stream_) {
            configStatus_.store(at.status, std::memory_order_release);
            if (i > 0 || !customConfig) {
                // keep log noise low; attempt index shown for non-default requests
            }
            SM_LOGW("Output opened: attempt=%d status=%d rate=%d format=%d sharing=%s",
                    i, at.status, stream_->getSampleRate(), static_cast<int>(stream_->getFormat()),
                    stream_->getSharingMode() == oboe::SharingMode::Exclusive ? "Exclusive" : "Shared");
            break;
        }
        SM_LOGW("Output attempt %d failed: %s", i, oboe::convertToText(result));
        stream_.reset();
    }
    if (result != oboe::Result::OK || !stream_) {
        SM_LOGE("openStream failed: %s", oboe::convertToText(result));
        stream_.reset();
        cachedOutputDeviceId_.store(-1, std::memory_order_release);
        cachedSampleRate_.store(48000, std::memory_order_release);
        cachedLatencyFrames_.store(0, std::memory_order_release);
        return false;
    }
    const auto startResult = stream_->requestStart();
    if (startResult != oboe::Result::OK) {
        SM_LOGE("requestStart failed: %s", oboe::convertToText(startResult));
        stream_->close();
        stream_.reset();
        cachedOutputDeviceId_.store(-1, std::memory_order_release);
        cachedSampleRate_.store(48000, std::memory_order_release);
        cachedLatencyFrames_.store(0, std::memory_order_release);
        return false;
    }
    cachedSampleRate_.store(stream_->getSampleRate(), std::memory_order_release);
    cachedOutputDeviceId_.store(stream_->getDeviceId(), std::memory_order_release);
    {
        const auto f = stream_->getFormat();
        cachedFormat_.store(f == oboe::AudioFormat::I16 ? 1 : f == oboe::AudioFormat::I24 ? 2 : f == oboe::AudioFormat::I32 ? 3 : 0,
                            std::memory_order_release);
    }

    // Use a larger queue only for Bluetooth: wireless routes are more
    // sensitive to app scheduling jitter. Wired and built-in routes retain
    // the lower-latency four-burst setting.
    applyOutputBufferSizeLocked();
    const int32_t burstFrames = stream_->getFramesPerBurst();
    const int32_t capacityFrames = stream_->getBufferCapacityInFrames();
    const int32_t effectiveBufferFrames = stream_->getBufferSizeInFrames();
    SM_LOGE("Oboe output started: rate=%d channels=%d burst=%d buffer=%d capacity=%d bluetooth=%d",
            stream_->getSampleRate(), stream_->getChannelCount(),
            burstFrames, effectiveBufferFrames, capacityFrames,
            bluetoothOutput_.load(std::memory_order_relaxed) ? 1 : 0);
    return true;
}

bool AudioEngine::start() {
    bool ok = false;
    {
        std::lock_guard<std::mutex> lock(streamMutex_);
        engineEnabled_.store(true, std::memory_order_release);
        ok = openStreamLocked();
    }
    if (ok) {
        consecutiveRecoveryFailures_.store(0, std::memory_order_release);
    } else {
        requestRecovery();
    }
    return ok;
}

void AudioEngine::stop() {
    engineEnabled_.store(false, std::memory_order_release);
    recoveryRequested_.store(false, std::memory_order_release);
    recoveryCv_.notify_one();
    std::lock_guard<std::mutex> lock(streamMutex_);
    if (stream_) {
        stream_->requestStop();
        stream_->close();
        stream_.reset();
        cachedOutputDeviceId_.store(-1, std::memory_order_release);
        cachedSampleRate_.store(48000, std::memory_order_release);
        cachedLatencyFrames_.store(0, std::memory_order_release);
    }
    paused_.store(false, std::memory_order_relaxed);
}

bool AudioEngine::restart() {
    engineEnabled_.store(true, std::memory_order_release);
    recoveryRequested_.store(false, std::memory_order_release);
    bool ok = false;
    {
        std::lock_guard<std::mutex> lock(streamMutex_);
        if (stream_) {
            stream_->requestStop();
            stream_->close();
            stream_.reset();
        cachedOutputDeviceId_.store(-1, std::memory_order_release);
            cachedSampleRate_.store(48000, std::memory_order_release);
            cachedLatencyFrames_.store(0, std::memory_order_release);
        }
        ok = openStreamLocked();
    }
    if (ok) {
        consecutiveRecoveryFailures_.store(0, std::memory_order_release);
    } else {
        requestRecovery();
    }
    return ok;
}

bool AudioEngine::setOutputDeviceId(int32_t deviceId) {
    std::lock_guard<std::mutex> lock(streamMutex_);
    const int32_t previousDeviceId = outputDeviceId_.load(std::memory_order_acquire);
    if (previousDeviceId == deviceId) return true;

    outputDeviceId_.store(deviceId, std::memory_order_release);
    if (!engineEnabled_.load(std::memory_order_acquire)) return true;

    if (stream_) {
        stream_->requestStop();
        stream_->close();
        stream_.reset();
        cachedOutputDeviceId_.store(-1, std::memory_order_release);
        cachedSampleRate_.store(48000, std::memory_order_release);
        cachedLatencyFrames_.store(0, std::memory_order_release);
    }
    if (openStreamLocked()) {
        consecutiveRecoveryFailures_.store(0, std::memory_order_release);
        return true;
    }

    // Keep playback usable if the selected route disappeared during switching.
    outputDeviceId_.store(previousDeviceId, std::memory_order_release);
    if (openStreamLocked()) {
        consecutiveRecoveryFailures_.store(0, std::memory_order_release);
        SM_LOGW("Requested output device %d unavailable; restored device %d",
                deviceId, previousDeviceId);
    } else {
        requestRecovery();
    }
    return false;
}

bool AudioEngine::push(int deck, const float* pcm, uint32_t frames) {
    if (deck < 0 || deck > 1 || !pcm) return false;
    return decks_[deck].write(pcm, frames);
}

void AudioEngine::setGain(int deck, float gain) {
    if (deck < 0 || deck > 1) return;
    gains_[deck].store(std::clamp(gain, 0.0f, 1.0f), std::memory_order_relaxed);
}

void AudioEngine::setNormalizationGain(int deck, float gain) noexcept {
    if (deck < 0 || deck > 1) return;
    normalizationTargets_[deck].store(std::clamp(gain, 0.000001f, 64.0f), std::memory_order_relaxed);
}

void AudioEngine::clearDeck(int deck) {
    if (deck >= 0 && deck <= 1) decks_[deck].requestClear();
}

std::array<uint64_t, 3> AudioEngine::deckStats(int deck) const noexcept {
    if (deck < 0 || deck > 1) return {0, 0, 0};
    return decks_[deck].stats();
}

float AudioEngine::gain(int deck) const noexcept {
    if (deck < 0 || deck > 1) return 0.0f;
    return gains_[deck].load(std::memory_order_relaxed);
}

int32_t AudioEngine::streamState() noexcept {
    std::lock_guard<std::mutex> lock(streamMutex_);
    if (!stream_) return -1;
    return static_cast<int32_t>(stream_->getState());
}

int32_t AudioEngine::xRunCount() noexcept {
    std::unique_lock<std::mutex> lock(streamMutex_, std::try_to_lock);
    if (!lock.owns_lock() || !stream_) return -1;
    const auto result = stream_->getXRunCount();
    return result ? result.value() : -1;
}

std::string AudioEngine::describeStream() noexcept {
    std::unique_lock<std::mutex> lock(streamMutex_, std::try_to_lock);
    if (!lock.owns_lock()) return "busy";
    if (!stream_) return "no-stream";
    const auto perf = stream_->getPerformanceMode();
    const char* perfName = perf == oboe::PerformanceMode::LowLatency ? "LowLatency"
        : perf == oboe::PerformanceMode::PowerSaving ? "PowerSaving" : "None";
    const auto xr = stream_->getXRunCount();
    return "rate=" + std::to_string(stream_->getSampleRate()) +
        " burst=" + std::to_string(stream_->getFramesPerBurst()) +
        " buffer=" + std::to_string(stream_->getBufferSizeInFrames()) +
        " capacity=" + std::to_string(stream_->getBufferCapacityInFrames()) +
        " perf=" + perfName +
        " format=" + std::to_string(static_cast<int>(stream_->getFormat())) +
        " cfg=" + std::to_string(configStatus_.load(std::memory_order_relaxed)) +
        " sharing=" + (stream_->getSharingMode() == oboe::SharingMode::Exclusive ? "Exclusive" : "Shared") +
        " api=" + (stream_->getAudioApi() == oboe::AudioApi::AAudio ? "AAudio" : "OpenSL") +
        " device=" + std::to_string(stream_->getDeviceId()) +
        " bluetoothFlag=" + std::to_string(bluetoothOutput_.load(std::memory_order_relaxed) ? 1 : 0) +
        " xruns=" + std::to_string(xr ? xr.value() : -1) +
        " cbMax=" + std::to_string(maxCallbackFrames_.load(std::memory_order_relaxed)) +
        " limiterMin=" + std::to_string(limiterMinGain_.exchange(1.0f, std::memory_order_relaxed));
}

uint64_t AudioEngine::underrunEvents(int deck) const noexcept {
    if (deck < 0 || deck > 1) return 0;
    return decks_[deck].underrunEvents();
}

float AudioEngine::masterGain() const noexcept {
    return masterGain_.load(std::memory_order_relaxed);
}

bool AudioEngine::isPaused() const noexcept {
    return paused_.load(std::memory_order_relaxed);
}

uint64_t AudioEngine::underrunFrames(int deck) const noexcept {
    if (deck < 0 || deck > 1) return 0;
    return decks_[deck].underrunFrames();
}

int64_t AudioEngine::outputLatencyFrames() noexcept {
    std::unique_lock<std::mutex> lock(streamMutex_, std::try_to_lock);
    if (!lock.owns_lock()) {
        return cachedLatencyFrames_.load(std::memory_order_acquire);
    }
    if (!stream_) {
        cachedLatencyFrames_.store(0, std::memory_order_release);
        return 0;
    }
    try {
        const auto timestamp = stream_->getTimestamp(CLOCK_MONOTONIC);
        if (!timestamp) {
            cachedLatencyFrames_.store(0, std::memory_order_release);
            return 0;
        }
        const int64_t written = stream_->getFramesWritten();
        const int64_t presented = timestamp.value().position;
        const int64_t latencyFrames = std::max<int64_t>(0, written - presented);
        cachedLatencyFrames_.store(latencyFrames, std::memory_order_release);
        return latencyFrames;
    } catch (...) {
        cachedLatencyFrames_.store(0, std::memory_order_release);
        return 0;
    }
}

int32_t AudioEngine::outputSampleRate() noexcept {
    return cachedSampleRate_.load(std::memory_order_acquire);
}

void AudioEngine::requestRecovery() noexcept {
    if (!engineEnabled_.load(std::memory_order_acquire) ||
        shuttingDown_.load(std::memory_order_acquire)) return;
    recoveryRequested_.store(true, std::memory_order_release);
    recoveryCv_.notify_one();
}

void AudioEngine::notifyRecoveryState(int32_t state, int32_t failures) noexcept {
    const auto callback = recoveryStateCallback_.load(std::memory_order_acquire);
    if (callback) callback(state, failures);
}

void AudioEngine::onErrorAfterClose(oboe::AudioStream*, oboe::Result error) {
    // Oboe error callback is not the audio data callback. Do not reopen inline:
    // signal the dedicated control thread, which serializes stream lifecycle.
    if (!engineEnabled_.load(std::memory_order_acquire)) return;
    SM_LOGW("Oboe onErrorAfterClose: %s; scheduling stream recovery",
            oboe::convertToText(error));
    requestRecovery();
}

void AudioEngine::recoveryLoop() {
    constexpr int32_t kUnavailableFailureThreshold = 5;
    constexpr int64_t kInitialBackoffMs = 200;
    constexpr int64_t kMaximumBackoffMs = 2000;

    while (!shuttingDown_.load(std::memory_order_acquire)) {
        std::unique_lock<std::mutex> waitLock(recoveryMutex_);
        recoveryCv_.wait(waitLock, [this] {
            return shuttingDown_.load(std::memory_order_acquire) ||
                   recoveryRequested_.load(std::memory_order_acquire);
        });
        waitLock.unlock();
        if (shuttingDown_.load(std::memory_order_acquire)) break;
        if (!recoveryRequested_.exchange(false, std::memory_order_acq_rel)) continue;

        int64_t backoffMs = kInitialBackoffMs;
        while (!shuttingDown_.load(std::memory_order_acquire) &&
               engineEnabled_.load(std::memory_order_acquire)) {
            bool opened = false;
            {
                std::lock_guard<std::mutex> lock(streamMutex_);
                if (!engineEnabled_.load(std::memory_order_acquire)) break;
                if (stream_) {
                    const auto state = stream_->getState();
                    if (state == oboe::StreamState::Starting ||
                        state == oboe::StreamState::Started) {
                        opened = true;
                    } else {
                        stream_->close();
                        stream_.reset();
        cachedOutputDeviceId_.store(-1, std::memory_order_release);
                        cachedSampleRate_.store(48000, std::memory_order_release);
                        cachedLatencyFrames_.store(0, std::memory_order_release);
                    }
                }
                if (!opened) opened = openStreamLocked();
            }

            if (opened) {
                consecutiveRecoveryFailures_.store(0, std::memory_order_release);
                notifyRecoveryState(kRecoveryStateAvailable, 0);
                SM_LOGW("Oboe stream recovered");
                break;
            }

            const int32_t failures =
                consecutiveRecoveryFailures_.fetch_add(1, std::memory_order_acq_rel) + 1;
            if (failures == 1) {
                notifyRecoveryState(kRecoveryStateRecovering, failures);
            } else if (failures == kUnavailableFailureThreshold) {
                notifyRecoveryState(kRecoveryStateUnavailable, failures);
            }

            std::unique_lock<std::mutex> retryLock(recoveryMutex_);
            recoveryCv_.wait_for(
                retryLock,
                std::chrono::milliseconds(backoffMs),
                [this] {
                    return shuttingDown_.load(std::memory_order_acquire) ||
                           !engineEnabled_.load(std::memory_order_acquire) ||
                           recoveryRequested_.load(std::memory_order_acquire);
                });
            if (shuttingDown_.load(std::memory_order_acquire) ||
                !engineEnabled_.load(std::memory_order_acquire)) break;
            if (recoveryRequested_.exchange(false, std::memory_order_acq_rel)) {
                backoffMs = kInitialBackoffMs;
            } else {
                backoffMs = std::min(backoffMs * 2, kMaximumBackoffMs);
            }
        }
    }
}

void AudioEngine::resetLimiter() noexcept {
    limiterDelay_.fill(0.0f);
    limiterRead_ = 0;
    limiterWrite_ = 0;
    limiterCount_ = 0;
    limiterPeakHead_ = 0;
    limiterPeakCount_ = 0;
    limiterInputFrames_ = 0;
    limiterGain_ = 1.0f;
    limiterAvgReduction_ = 0.0f;
}

void AudioEngine::convertToFormat(const float* src, uint8_t* dst, int samples, oboe::AudioFormat fmt) noexcept {
    auto rnd = [this]() {
        ditherState_ ^= ditherState_ << 13;
        ditherState_ ^= ditherState_ >> 17;
        ditherState_ ^= ditherState_ << 5;
        return static_cast<float>(ditherState_ >> 8) * (1.0f / 16777216.0f);
    };
    for (int i = 0; i < samples; ++i) {
        const float x = std::clamp(src[i], -1.0f, 1.0f);
        if (fmt == oboe::AudioFormat::I16) {
            // TPDF dither (+/-1 LSB) hides truncation distortion at low levels.
            const float v = x * 32767.0f + (rnd() - rnd());
            const int16_t q = static_cast<int16_t>(std::clamp(std::lrintf(v), -32768L, 32767L));
            std::memcpy(dst + i * 2, &q, 2);
        } else if (fmt == oboe::AudioFormat::I24) {
            const int32_t q = static_cast<int32_t>(std::clamp(std::lrintf(x * 8388607.0f), -8388608L, 8388607L));
            dst[i * 3] = static_cast<uint8_t>(q & 0xFF);
            dst[i * 3 + 1] = static_cast<uint8_t>((q >> 8) & 0xFF);
            dst[i * 3 + 2] = static_cast<uint8_t>((q >> 16) & 0xFF);
        } else { // I32
            const int32_t q = static_cast<int32_t>(std::clamp(std::llrint(static_cast<double>(x) * 2147483647.0),
                                                              -2147483648LL, 2147483647LL));
            std::memcpy(dst + i * 4, &q, 4);
        }
    }
}

oboe::DataCallbackResult AudioEngine::onAudioReady(
    oboe::AudioStream* audioStream, void* audioData, int32_t numFrames) {
    auto* out = static_cast<float*>(audioData);
    if (numFrames <= 0) return oboe::DataCallbackResult::Continue;
    outputFrames_.fetch_add(static_cast<int64_t>(numFrames), std::memory_order_relaxed);
    // Seek / track-change clears must be serviced even while paused, otherwise the
    // producer's write() is refused until playback resumes.
    bool deckWasCleared = false;
    for (int d = 0; d < 2; ++d) {
        if (decks_[d].serviceClear()) {
            deckPrimed_[d] = false;
            deckPrimeWait_[d] = 0;
            deckWasCleared = true;
        }
    }
    if (deckWasCleared) resetLimiter();
    if (paused_.load(std::memory_order_relaxed)) {
        std::memset(audioData, 0, static_cast<size_t>(numFrames) *
                    static_cast<size_t>(audioStream ? audioStream->getBytesPerFrame() : 8));
        // Do not let the limiter's delayed samples from the previous track leak
        // into the first callback after resume.
        resetLimiter();
        wasPaused_ = true;
        resumeRampRemaining_ = 0;
        resumeRampTotalFrames_ = 0;
        return oboe::DataCallbackResult::Continue;
    }

    const float outputRate = audioStream && audioStream->getSampleRate() > 0
        ? static_cast<float>(audioStream->getSampleRate()) : 48000.0f;
    const int32_t callbackRate = static_cast<int32_t>(outputRate);
    const int32_t callbackFormat = audioStream
        ? static_cast<int32_t>(audioStream->getFormat())
        : static_cast<int32_t>(oboe::AudioFormat::Float);
    // Stream reopen, sample-rate or output-format changes invalidate all delayed PCM.
    if (limiterStream_ != audioStream || limiterSampleRate_ != callbackRate ||
        limiterFormat_ != callbackFormat) {
        limiterStream_ = audioStream;
        limiterSampleRate_ = callbackRate;
        limiterFormat_ = callbackFormat;
        resetLimiter();
    }
    if (numFrames > maxCallbackFrames_.load(std::memory_order_relaxed)) {
        maxCallbackFrames_.store(numFrames, std::memory_order_relaxed);
    }
    // Bluetooth (non-LowLatency) streams can use very large bursts (e.g. 4810 frames).
    // Render in fixed-size chunks instead of rejecting large callbacks as silence.
    constexpr int kChunkFrames = 2048;
    const oboe::AudioFormat streamFormat = audioStream ? audioStream->getFormat() : oboe::AudioFormat::Float;
    int done = 0;
    if (streamFormat == oboe::AudioFormat::Float || streamFormat == oboe::AudioFormat::Unspecified) {
        while (done < numFrames) {
            const int chunk = std::min(kChunkFrames, numFrames - done);
            renderChunk(out + done * 2, chunk, outputRate);
            done += chunk;
        }
    } else {
        const int bytesPerSample = streamFormat == oboe::AudioFormat::I16 ? 2 :
                                   streamFormat == oboe::AudioFormat::I24 ? 3 : 4;
        auto* dst = static_cast<uint8_t*>(audioData);
        while (done < numFrames) {
            const int chunk = std::min(kChunkFrames, numFrames - done);
            renderChunk(floatScratch_.data(), chunk, outputRate);
            convertToFormat(floatScratch_.data(), dst + static_cast<size_t>(done) * 2u * bytesPerSample,
                            chunk * 2, streamFormat);
            done += chunk;
        }
    }
    return oboe::DataCallbackResult::Continue;
}

void AudioEngine::renderChunk(float* out, int numFrames, float outputRate) noexcept {
    {
        // Fixed 1.5 ms look-ahead, converted from the actual Oboe output rate.
        const uint32_t desired = std::clamp<uint32_t>(
            static_cast<uint32_t>(std::lround(outputRate * (kLimiterLookaheadMs / 1000.0f))),
            1u, static_cast<uint32_t>(kMaxLookaheadFrames));
        if (desired != lookahead_) {
            lookahead_ = desired;
            resetLimiter();
        }
    }
    // Fixed-size stack buffers; no allocation, mutex, logging or JNI here.
    constexpr int kMaxCallbackFrames = 2048;
    std::array<float, kMaxCallbackFrames * 2> a;
    std::array<float, kMaxCallbackFrames * 2> b;
    const float ga = gains_[0].load(std::memory_order_relaxed);
    const float gb = gains_[1].load(std::memory_order_relaxed);
    const float master = masterGain_.load(std::memory_order_relaxed) *
        outputRouteGain_.load(std::memory_order_relaxed) * globalGain_.load(std::memory_order_relaxed);
    if (wasPaused_) {
        wasPaused_ = false;
        resumeRampTotalFrames_ = std::max<uint32_t>(
            1u, static_cast<uint32_t>(outputRate * 0.010f));
        resumeRampRemaining_ = resumeRampTotalFrames_;
    }
    constexpr float kNormalizationRampMs = 100.0f;
    const uint32_t kNormalizationRampFrames = std::max<uint32_t>(
        1u, static_cast<uint32_t>(outputRate * (kNormalizationRampMs / 1000.0f)));
    const float normalizationTargetA = normalizationTargets_[0].load(std::memory_order_relaxed);
    const float normalizationTargetB = normalizationTargets_[1].load(std::memory_order_relaxed);
    if (std::abs(normalizationTargetA - normalizationRampTarget_[0]) > 0.0001f) {
        normalizationRampTarget_[0] = normalizationTargetA;
        normalizationRampRemaining_[0] = kNormalizationRampFrames;
    }
    if (std::abs(normalizationTargetB - normalizationRampTarget_[1]) > 0.0001f) {
        normalizationRampTarget_[1] = normalizationTargetB;
        normalizationRampRemaining_[1] = kNormalizationRampFrames;
    }

    // Always service clear requests, but do not consume a preloaded deck while
    // its gain is zero. Otherwise Deck B would play silently before crossfade.
    bool deckWasCleared = false;
    for (int d = 0; d < 2; ++d) {
        if (decks_[d].serviceClear()) {
            deckPrimed_[d] = false;
            deckPrimeWait_[d] = 0;
            deckWasCleared = true;
        }
    }
    if (deckWasCleared) resetLimiter();
    // Pre-buffer ~150 ms before a freshly started/sought deck is consumed (give up after
    // 1.5 s so very short tracks or a slow decoder still start). A preloaded deck that is
    // already full primes instantly.
    const uint32_t primeFrames = std::max<uint32_t>(1u, static_cast<uint32_t>(outputRate * (primeMs_.load(std::memory_order_relaxed) / 1000.0f)));
    const uint32_t primeTimeout = static_cast<uint32_t>(outputRate * 1.5f);
    float* const deckOut[2] = {a.data(), b.data()};
    const float deckGain[2] = {ga, gb};
    for (int d = 0; d < 2; ++d) {
        bool play = deckGain[d] > 0.00001f;
        if (play && !deckPrimed_[d]) {
            if (decks_[d].available() >= primeFrames || deckPrimeWait_[d] >= primeTimeout) {
                deckPrimed_[d] = true;
            } else {
                deckPrimeWait_[d] += static_cast<uint32_t>(numFrames);
                play = false; // still pre-buffering: silence, and not counted as an underrun
            }
        }
        if (play) decks_[d].read(deckOut[d], static_cast<uint32_t>(numFrames));
        else std::fill(deckOut[d], deckOut[d] + numFrames * 2, 0.0f);
    }

    // The 1.5 ms delay line gives the peak detector time to see upcoming samples.
    // Attack is therefore immediate: the minimum safe gain of the whole look-ahead
    // window is applied to both channels, avoiding transient overshoot and stereo drift.
    const float releaseMsBase = std::clamp(
        limiterReleaseMs_.load(std::memory_order_relaxed), 50.0f, 120.0f);
    const float releaseFast = std::exp(-1.0f / (releaseMsBase * 0.001f * outputRate));
    const float releaseSlowMs = std::clamp(releaseMsBase * 2.5f, 200.0f, 300.0f);
    const float releaseSlow = std::exp(-1.0f / (releaseSlowMs * 0.001f * outputRate));
    const float avgCoeff = 1.0f - std::exp(-1.0f / (0.25f * outputRate));
    const float rawLimiterCeiling = limiterCeiling_.load(std::memory_order_relaxed);
    const float limiterCeiling = std::isfinite(rawLimiterCeiling)
        ? std::clamp(rawLimiterCeiling, 0.01f, 1.0f) : kDefaultLimiterCeilingLinear;
    const float kneeStart = limiterCeiling * std::pow(
        10.0f, -limiterKneeDb_.load(std::memory_order_relaxed) / 20.0f);
    const float kneeWidth = std::max(limiterCeiling - kneeStart, 1.0e-4f);
    const bool limiterOn = limiterEnabled_.load(std::memory_order_relaxed);
    float chunkMinGain = 1.0f;
    for (int frame = 0; frame < numFrames; ++frame) {
        for (int deck = 0; deck < 2; ++deck) {
            if (normalizationRampRemaining_[deck] > 0) {
                normalizationCurrent_[deck] +=
                    (normalizationRampTarget_[deck] - normalizationCurrent_[deck]) /
                    static_cast<float>(normalizationRampRemaining_[deck]);
                --normalizationRampRemaining_[deck];
            } else {
                normalizationCurrent_[deck] = normalizationRampTarget_[deck];
            }
        }

        const float aL = std::isfinite(a[frame * 2]) ? a[frame * 2] : 0.0f;
        const float aR = std::isfinite(a[frame * 2 + 1]) ? a[frame * 2 + 1] : 0.0f;
        const float bL = std::isfinite(b[frame * 2]) ? b[frame * 2] : 0.0f;
        const float bR = std::isfinite(b[frame * 2 + 1]) ? b[frame * 2 + 1] : 0.0f;
        const float mixedLeft =
            (aL * ga * normalizationCurrent_[0] + bL * gb * normalizationCurrent_[1]) * master;
        const float mixedRight =
            (aR * ga * normalizationCurrent_[0] + bR * gb * normalizationCurrent_[1]) * master;
        limiterDelay_[limiterWrite_ * 2u] =
            std::isfinite(mixedLeft) ? mixedLeft : 0.0f;
        limiterDelay_[limiterWrite_ * 2u + 1u] =
            std::isfinite(mixedRight) ? mixedRight : 0.0f;

        const uint32_t write = limiterWrite_;
        limiterWrite_ = (limiterWrite_ + 1u) % (lookahead_ + 1u);
        if (limiterCount_ < lookahead_ + 1u) ++limiterCount_;

        if (limiterCount_ <= lookahead_) {
            out[frame * 2] = 0.0f;
            out[frame * 2 + 1] = 0.0f;
            continue;
        }

        // Monotonic deque over the linked stereo peak: every frame is inserted
        // and removed at most once (O(1) amortized).
        const uint64_t sequence = limiterInputFrames_++;
        const float framePeak = std::max(
            std::fabs(limiterDelay_[write * 2u]),
            std::fabs(limiterDelay_[write * 2u + 1u]));
        while (limiterPeakCount_ > 0) {
            const uint32_t front = limiterPeakHead_;
            if (limiterPeakSequence_[front] + lookahead_ >= sequence) break;
            limiterPeakHead_ = (limiterPeakHead_ + 1u) % (lookahead_ + 1u);
            --limiterPeakCount_;
        }
        while (limiterPeakCount_ > 0) {
            const uint32_t back = (limiterPeakHead_ + limiterPeakCount_ - 1u) %
                                  (lookahead_ + 1u);
            if (limiterPeakValues_[back] > framePeak) break;
            --limiterPeakCount_;
        }
        const uint32_t insert = (limiterPeakHead_ + limiterPeakCount_) %
                                (lookahead_ + 1u);
        limiterPeakSequence_[insert] = sequence;
        limiterPeakValues_[insert] = framePeak;
        ++limiterPeakCount_;

        const float peak = limiterPeakValues_[limiterPeakHead_];
        float targetGain = 1.0f;
        if (peak > 0.0f) {
            if (limiterOn) {
                // Soft knee starts below the ceiling but can never exceed it.
                float softPeak = peak;
                if (peak > kneeStart) {
                    const float over = (peak - kneeStart) / kneeWidth;
                    softPeak = kneeStart + kneeWidth * (over / (1.0f + over));
                }
                targetGain = std::min(1.0f, softPeak / peak);
            } else {
                // Limiter-off is not a naked bypass: apply only the instantaneous
                // peak-budget attenuation required to keep the mixed signal safe.
                targetGain = std::min(1.0f, limiterCeiling / peak);
            }
        }

        if (targetGain < limiterGain_) {
            // Look-ahead has already exposed the transient; do not slew the attack.
            limiterGain_ = targetGain;
        } else if (limiterOn) {
            const float depth = std::clamp(limiterAvgReduction_ / 0.2f, 0.0f, 1.0f);
            const float releaseCoeff = releaseFast + (releaseSlow - releaseFast) * depth;
            limiterGain_ = std::min(
                targetGain, 1.0f - (1.0f - limiterGain_) * releaseCoeff);
        } else {
            limiterGain_ = targetGain;
        }
        limiterAvgReduction_ +=
            ((1.0f - limiterGain_) - limiterAvgReduction_) * avgCoeff;
        chunkMinGain = std::min(chunkMinGain, limiterGain_);

        const uint32_t read = limiterRead_;
        const float limitedLeft = limiterDelay_[read * 2u] * limiterGain_;
        const float limitedRight = limiterDelay_[read * 2u + 1u] * limiterGain_;
        float resumeGain = 1.0f;
        if (resumeRampRemaining_ > 0) {
            resumeGain = static_cast<float>(
                resumeRampTotalFrames_ - resumeRampRemaining_ + 1u) /
                static_cast<float>(resumeRampTotalFrames_);
            --resumeRampRemaining_;
        }
        out[frame * 2] =
            softSafetyClip(limitedLeft, limiterCeiling) * resumeGain;
        out[frame * 2 + 1] =
            softSafetyClip(limitedRight, limiterCeiling) * resumeGain;
        limiterRead_ = (limiterRead_ + 1u) % (lookahead_ + 1u);
        --limiterCount_;
    }
    if (chunkMinGain < limiterMinGain_.load(std::memory_order_relaxed)) {
        limiterMinGain_.store(chunkMinGain, std::memory_order_relaxed);
    }
    if (chunkMinGain < limiterMinGainUi_.load(std::memory_order_relaxed)) {
        limiterMinGainUi_.store(chunkMinGain, std::memory_order_relaxed);
    }
}
} // namespace sonicmix
