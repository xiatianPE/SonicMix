#include "PrototypeMixer.h"
#include <algorithm>
#include <cmath>

namespace sonicmix::prototype {
namespace {
constexpr float kHalfPi = 1.57079632679489661923f;
constexpr float kPi = 3.14159265358979323846f;
inline float clamp01(float value) noexcept { return std::clamp(value, 0.0f, 1.0f); }
inline float smoothstep(float value) noexcept {
 const float x = clamp01(value);
 return x * x * (3.0f - 2.0f * x);
}
}

void Mixer::setCrossfade(float p, bool active) noexcept {
 scheduled_.store(false, std::memory_order_release);
 progress_.store(clamp01(p), std::memory_order_relaxed);
 active_.store(active, std::memory_order_release);
}
void Mixer::setTransition(uint64_t startFrame, uint64_t durationFrames, int outgoingDeck, bool bassSwap) noexcept {
 outgoingDeck = outgoingDeck == 1 ? 1 : 0;
 outgoingDeck_.store(outgoingDeck, std::memory_order_relaxed);
 transitionStartFrame_.store(startFrame, std::memory_order_relaxed);
 transitionDurationFrames_.store(std::max<uint64_t>(1, durationFrames), std::memory_order_relaxed);
 bassSwap_.store(bassSwap, std::memory_order_relaxed);
 scheduled_.store(true, std::memory_order_release);
 active_.store(true, std::memory_order_release);
 resetFilterState_.store(true, std::memory_order_release);
}
void Mixer::setActiveDeck(int deck) noexcept {
 if (deck == 0 || deck == 1) deck_.store(deck, std::memory_order_release);
}
void Mixer::setDeckGain(int deck, float gain) noexcept {
 const float value = std::clamp(gain, 0.0f, 8.0f);
 if (deck == 0) deckGainA_.store(value, std::memory_order_relaxed);
 else if (deck == 1) deckGainB_.store(value, std::memory_order_relaxed);
}
void Mixer::setNormalizationGain(int deck, float gain) noexcept {
 const float value = std::clamp(gain, 0.0f, 64.0f);
 if (deck == 0) normalizationA_.store(value, std::memory_order_relaxed);
 else if (deck == 1) normalizationB_.store(value, std::memory_order_relaxed);
}
void Mixer::setMasterGain(float gain) noexcept { masterGain_.store(std::clamp(gain, 0.0f, 8.0f), std::memory_order_relaxed); }
void Mixer::setRouteGain(float gain) noexcept { routeGain_.store(std::clamp(gain, 0.0f, 8.0f), std::memory_order_relaxed); }
void Mixer::setGlobalGain(float gain) noexcept { globalGain_.store(std::clamp(gain, 0.0f, 8.0f), std::memory_order_relaxed); }
void Mixer::setSampleRate(int32_t sampleRate) noexcept {
 const float rate = static_cast<float>(std::max(1, sampleRate));
 lowpassAlpha_.store(1.0f - std::exp(-2.0f * kPi * 200.0f / rate), std::memory_order_relaxed);
}
void Mixer::process(const float* a, const float* b, float* out, uint32_t frames, uint64_t outputFrameStart) noexcept {
 const bool mix = active_.load(std::memory_order_acquire);
 const bool scheduled = scheduled_.load(std::memory_order_acquire);
 const float fixedProgress = progress_.load(std::memory_order_relaxed);
 const int selectedDeck = deck_.load(std::memory_order_acquire);
 const int outgoing = scheduled ? outgoingDeck_.load(std::memory_order_relaxed) : selectedDeck;
 const float deckEnabledA = mix ? 1.0f : (selectedDeck == 0 ? 1.0f : 0.0f);
 const float deckEnabledB = mix ? 1.0f : (selectedDeck == 1 ? 1.0f : 0.0f);
 const float normA = normalizationA_.load(std::memory_order_relaxed) * (mix ? 1.0f : deckGainA_.load(std::memory_order_relaxed));
 const float normB = normalizationB_.load(std::memory_order_relaxed) * (mix ? 1.0f : deckGainB_.load(std::memory_order_relaxed));
 const float master = masterGain_.load(std::memory_order_relaxed) *
                      routeGain_.load(std::memory_order_relaxed) *
                      globalGain_.load(std::memory_order_relaxed);
 const uint64_t start = transitionStartFrame_.load(std::memory_order_relaxed);
 const uint64_t duration = std::max<uint64_t>(1, transitionDurationFrames_.load(std::memory_order_relaxed));
 const bool bassSwap = scheduled && bassSwap_.load(std::memory_order_relaxed);
 const float lowpassAlpha = lowpassAlpha_.load(std::memory_order_relaxed);
 if (resetFilterState_.exchange(false, std::memory_order_acq_rel)) {
  lowpassA_[0] = lowpassA_[1] = 0.0f;
  lowpassB_[0] = lowpassB_[1] = 0.0f;
 }

 for (uint32_t frame = 0; frame < frames; ++frame) {
  float p = fixedProgress;
  if (scheduled) {
   const uint64_t absoluteFrame = outputFrameStart + frame;
   p = absoluteFrame <= start ? 0.0f :
       clamp01(static_cast<float>(absoluteFrame - start) / static_cast<float>(duration));
  }
  const float fadeOut = mix ? std::cos(p * kHalfPi) : 1.0f;
  const float fadeIn = mix ? std::sin(p * kHalfPi) : 0.0f;
  const float fadeGainA = outgoing == 0 ? fadeOut : fadeIn;
  const float fadeGainB = outgoing == 1 ? fadeOut : fadeIn;
  const float inA = fadeGainA * normA * deckEnabledA;
  const float inB = fadeGainB * normB * deckEnabledB;
   for (int channel = 0; channel < 2; ++channel) {
   const uint32_t index = frame * 2u + static_cast<uint32_t>(channel);
   const float sampleA = a[index];
   const float sampleB = b[index];
   float mixed;
   if (bassSwap) {
    lowpassA_[channel] += lowpassAlpha * (sampleA - lowpassA_[channel]);
    lowpassB_[channel] += lowpassAlpha * (sampleB - lowpassB_[channel]);
    const float highA = sampleA - lowpassA_[channel];
    const float highB = sampleB - lowpassB_[channel];
    const float bassOut = 1.0f - smoothstep((p - 0.495f) / 0.005f);
    const float bassIn = smoothstep((p - 0.500f) / 0.005f);
    const float bassA = outgoing == 0 ? bassOut : bassIn;
    const float bassB = outgoing == 1 ? bassOut : bassIn;
    const float gainA = normA * deckEnabledA;
    const float gainB = normB * deckEnabledB;
    mixed = ((highA * fadeGainA + lowpassA_[channel] * bassA) * gainA +
             (highB * fadeGainB + lowpassB_[channel] * bassB) * gainB) * master;
   } else {
    mixed = (sampleA * inA + sampleB * inB) * master;
   }
   out[index] = mixed;
  }
 }
}
}
