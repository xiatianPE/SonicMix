#pragma once
#include <atomic>
#include <cstdint>

namespace sonicmix::prototype {
class Mixer final {
public:
 void setCrossfade(float p, bool active) noexcept;
 void setTransition(uint64_t startFrame, uint64_t durationFrames, int outgoingDeck, bool bassSwap) noexcept;
 void setActiveDeck(int deck) noexcept;
 bool isCrossfading() const noexcept { return active_.load(std::memory_order_acquire); }
 bool isScheduledTransition() const noexcept { return scheduled_.load(std::memory_order_acquire); }
 uint64_t transitionStartFrame() const noexcept { return transitionStartFrame_.load(std::memory_order_acquire); }
 int outgoingDeck() const noexcept { return outgoingDeck_.load(std::memory_order_acquire); }
 int activeDeck() const noexcept { return deck_.load(std::memory_order_acquire); }
 void setDeckGain(int deck, float gain) noexcept;
 void setNormalizationGain(int deck, float gain) noexcept;
 void setMasterGain(float gain) noexcept;
 void setRouteGain(float gain) noexcept;
 void setGlobalGain(float gain) noexcept;
 void setSampleRate(int32_t sampleRate) noexcept;
 void process(const float* a, const float* b, float* out, uint32_t frames, uint64_t outputFrameStart) noexcept;
private:
 std::atomic<float> progress_{0}, deckGainA_{1}, deckGainB_{1};
 std::atomic<float> normalizationA_{1}, normalizationB_{1}, masterGain_{1}, routeGain_{1}, globalGain_{1};
 std::atomic<bool> active_{false}, scheduled_{false}, bassSwap_{false};
 std::atomic<int> deck_{0}, outgoingDeck_{0};
 std::atomic<uint64_t> transitionStartFrame_{0}, transitionDurationFrames_{1};
 std::atomic<bool> resetFilterState_{false};
 std::atomic<float> lowpassAlpha_{0.0f};
 float lowpassA_[2]{0.0f, 0.0f};
 float lowpassB_[2]{0.0f, 0.0f};
};
}
