#pragma once

#include <array>
#include <atomic>
#include <cstdint>
#include <memory>

#include "AudioOutput.h"
#include "PrototypeMixer.h"
#include "PrototypeGainLimiter.h"

namespace sonicmix::prototype {

class AudioEngine final {
public:
    AudioEngine() = default;
    ~AudioEngine();

    bool start();
    void stop();

    bool push(int deck, const float* pcm, uint32_t frames) noexcept;
    void clearDeck(int deck) noexcept;

    void setCrossfade(float progress, bool active) noexcept {
        mixer_.setCrossfade(progress, active);
    }
    void setActiveDeck(int deck) noexcept { mixer_.setActiveDeck(deck); }

    int32_t sampleRate() const noexcept;
    void render(float* output, int32_t frames) noexcept;

    void metrics(float* output) noexcept;
    void counters(int64_t* output) noexcept;
    uint32_t bufferedFrames(int deck) const noexcept;

private:
    static constexpr uint32_t CAP = 65536;
    static constexpr uint32_t MASK = CAP - 1;
    static constexpr uint32_t MAX_CB = 8192;

    struct Ring {
        std::array<float, CAP * 2> data{};
        std::atomic<uint32_t> w{0}, r{0}, gen{0}, ack{0};
        std::atomic<uint64_t> under{0};

        bool write(const float*, uint32_t) noexcept;
        void clear() noexcept { gen.fetch_add(1, std::memory_order_release); }
        void read(float*, uint32_t) noexcept;
        void serviceClear() noexcept;
        uint32_t available() const noexcept {
            return w.load(std::memory_order_acquire) -
                   r.load(std::memory_order_acquire);
        }
    };

    static void pullThunk(void* context, float* output,
                          int32_t frames) noexcept;

    std::unique_ptr<sonicmix::audio::AudioOutput> output_;
    Ring decks_[2];
    Mixer mixer_;
    GainLimiter limiter_;

    std::atomic<uint64_t> sumSqMicro_{0}, samples_{0};
    std::atomic<float> peak_{0};
    std::array<float, MAX_CB * 2> a_{}, b_{}, mix_{};
};

} // namespace sonicmix::prototype
