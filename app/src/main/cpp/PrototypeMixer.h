#pragma once
#include <atomic>
#include <cstdint>
namespace sonicmix::prototype {
class Mixer final {
public:
 void setCrossfade(float p,bool active) noexcept;
 void setActiveDeck(int deck) noexcept;
 bool isCrossfading() const noexcept { return active_.load(std::memory_order_acquire); }
 int activeDeck() const noexcept { return deck_.load(std::memory_order_acquire); }
 void setDeckGain(int deck,float gain) noexcept;
 void setNormalizationGain(int deck,float gain) noexcept;
 void setMasterGain(float gain) noexcept;
 void setRouteGain(float gain) noexcept;
 void setGlobalGain(float gain) noexcept;
 void process(const float* a,const float* b,float* out,uint32_t frames) const noexcept;
private:
 std::atomic<float> progress_{0},deckGainA_{1},deckGainB_{1};
 std::atomic<float> normalizationA_{1},normalizationB_{1},masterGain_{1},routeGain_{1},globalGain_{1};
 std::atomic<bool> active_{false};
 std::atomic<int> deck_{0};
};
}
