#pragma once
#include <oboe/Oboe.h>
#include <array>
#include <atomic>
#include <algorithm>
#include <cstdint>
#include <memory>

namespace sonicmix {
constexpr uint32_t kCapacityFrames = 32768;
constexpr int kChannels = 2;

class RingBuffer {
public:
    bool write(const float* src, uint32_t frames) noexcept {
        const uint32_t w = writePos.load(std::memory_order_relaxed);
        const uint32_t r = readPos.load(std::memory_order_acquire);
        if (frames > kCapacityFrames - (w - r)) return false;
        for (uint32_t i = 0; i < frames * 2; ++i)
            samples[((w * 2u) + i) % (kCapacityFrames * 2u)] = src[i];
        writePos.store(w + frames, std::memory_order_release);
        return true;
    }

    uint32_t read(float* dst, uint32_t frames) noexcept {
        const uint32_t r = readPos.load(std::memory_order_relaxed);
        const uint32_t w = writePos.load(std::memory_order_acquire);
        const uint32_t count = std::min(frames, w - r);
        for (uint32_t i = 0; i < count * 2; ++i)
            dst[i] = samples[((r * 2u) + i) % (kCapacityFrames * 2u)];
        readPos.store(r + count, std::memory_order_release);
        return count;
    }

    void reset() noexcept {
        readPos.store(0, std::memory_order_relaxed);
        writePos.store(0, std::memory_order_relaxed);
    }
private:
    alignas(64) std::array<float, kCapacityFrames * 2> samples{};
    alignas(64) std::atomic<uint32_t> writePos{0};
    alignas(64) std::atomic<uint32_t> readPos{0};
};

class AudioEngine final : public oboe::AudioStreamDataCallback {
public:
    bool start();
    void stop();
    bool push(int deck, const float* pcm, uint32_t frames);
    void setGain(int deck, float gain);
    void setPaused(bool paused) { paused_.store(paused, std::memory_order_relaxed); }
    void clearDeck(int deck);
    oboe::DataCallbackResult onAudioReady(
        oboe::AudioStream*, void* audioData, int32_t numFrames) override;
private:
    std::shared_ptr<oboe::AudioStream> stream_;
    RingBuffer decks_[2];
    std::atomic<float> gains_[2]{1.0f, 0.0f};
    std::atomic<bool> paused_{false};
};
}
