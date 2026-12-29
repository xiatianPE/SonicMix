#include "PrototypeMixer.h"
#include <algorithm>
#include <cmath>

namespace sonicmix::prototype {
namespace {
constexpr float kHalfPi = 1.57079632679489661923f;
constexpr float kPi = 3.14159265358979323846f;
constexpr float kBassSwapHalfWidth = 0.05f;
constexpr float kFadeShape = 0.25f;
constexpr float kGainSmoothSeconds = 0.004f;
constexpr float kSweepOutMinHz = 25.0f;
constexpr float kSweepOutCurve = 1.6f;
constexpr float kSweepOutQ = 1.25f;
constexpr float kSweepInQ = 0.8f;
constexpr double kBassCrossoverHz = 200.0;
constexpr double kTrebleCrossoverHz = 3500.0;
constexpr float kTrebleFadeStart = 0.0f;
constexpr float kTrebleFadeEnd = 0.85f;
constexpr float kLateEntryStart = 0.75f;
constexpr float kLateBassStart = 0.80f;
constexpr float kLateBassEnd = 0.95f;
constexpr float kMidHalfWindow = 0.38f;
constexpr float kMidMaxHalfSeconds = 4.5f;
inline void fadePair(float p, float from, float to, float& outGain, float& inGain) noexcept {
 const float x = std::clamp((p - from) / (to - from), 0.0f, 1.0f);
 const float s = x * x * (3.0f - 2.0f * x);
 outGain = std::cos(s * 1.57079632679489661923f);
 inGain = std::sin(s * 1.57079632679489661923f);
}
inline double biquadTick(double x, double b0, double b1, double b2, double a1, double a2, double& z1, double& z2) noexcept {
 const double y = b0 * x + z1;
 z1 = b1 * x - a1 * y + z2;
 z2 = b2 * x - a2 * y;
 return y;
}
constexpr uint32_t kSweepControlMask = 15u;
struct SweepCoeff { float a1{1}, a2{0}, a3{0}, k{1}; };
inline SweepCoeff makeSweepCoeff(float cutoffHz, float q, float sampleRate) noexcept {
 const float fc = std::clamp(cutoffHz, 10.0f, sampleRate * 0.45f);
 const float g = std::tan(3.14159265358979323846f * fc / sampleRate);
 SweepCoeff c;
 c.k = 1.0f / std::max(q, 0.1f);
 c.a1 = 1.0f / (1.0f + g * (g + c.k));
 c.a2 = g * c.a1;
 c.a3 = g * c.a2;
 return c;
}
inline void svfTick(float x, float& ic1, float& ic2, const SweepCoeff& c, float& low, float& high) noexcept {
 const float v3 = x - ic2;
 const float v1 = c.a1 * ic1 + c.a2 * v3;
 const float v2 = ic2 + c.a2 * ic1 + c.a3 * v3;
 ic1 = 2.0f * v1 - ic1;
 ic2 = 2.0f * v2 - ic2;
 low = v2;
 high = x - c.k * v1 - v2;
}
inline float clamp01(float value) noexcept { return std::clamp(value, 0.0f, 1.0f); }
inline float smoothstep(float value) noexcept {
 const float x = clamp01(value);
 return x * x * (3.0f - 2.0f * x);
}
inline float ramp(float p, float from, float to) noexcept { return smoothstep((p - from) / (to - from)); }
inline void curveGains(int curve, float p, float& out, float& in) noexcept {
 constexpr float half = 1.57079632679489661923f;
 switch (curve) {
  case 1: out = std::sqrt(clamp01(1.0f - p)); in = std::sqrt(clamp01((p - kLateEntryStart) / (1.0f - kLateEntryStart))); break;
  case 2: out = std::cos(ramp(p, 0.6f, 1.0f) * half); in = std::sin(ramp(p, 0.0f, 0.7f) * half); break;
  case 3: out = std::cos(ramp(p, 0.4f, 1.0f) * half); in = std::sin(ramp(p, 0.0f, 0.35f) * half); break;
  case 5: out = 1.0f; in = 1.0f; break;
  case 6: out = 1.0f; in = std::sin(ramp(p, 0.0f, 0.25f) * half); break;
  default: out = std::cos(ramp(p, 0.3f, 0.7f) * half); in = std::sin(ramp(p, 0.3f, 0.7f) * half); break;
 }
}
}

void Mixer::setCrossfade(float p, bool active) noexcept {
 scheduled_.store(false, std::memory_order_release);
 progress_.store(clamp01(p), std::memory_order_relaxed);
 active_.store(active, std::memory_order_release);
}
void Mixer::setTransition(uint64_t startFrame, uint64_t durationFrames, int outgoingDeck, bool bassSwap,
                          uint64_t bassSwapCenterFrames, uint64_t bassSwapHalfWidthFrames,
                          int transitionProfile) noexcept {
 outgoingDeck = outgoingDeck == 1 ? 1 : 0;
 bassSwapCenterFrames_.store(bassSwapCenterFrames, std::memory_order_relaxed);
 bassSwapHalfWidthFrames_.store(bassSwapHalfWidthFrames, std::memory_order_relaxed);
 outgoingDeck_.store(outgoingDeck, std::memory_order_relaxed);
 transitionStartFrame_.store(startFrame, std::memory_order_relaxed);
 transitionDurationFrames_.store(std::max<uint64_t>(1, durationFrames), std::memory_order_relaxed);
 bassSwap_.store(bassSwap, std::memory_order_relaxed);
 transitionProfile_.store(std::clamp(transitionProfile, 0, 7), std::memory_order_relaxed);
 scheduled_.store(true, std::memory_order_release);
 active_.store(true, std::memory_order_release);
}
void Mixer::setActiveDeck(int deck) noexcept {
 if (deck == 0 || deck == 1) deck_.store(deck, std::memory_order_release);
}
void Mixer::handoff(int from, int to) noexcept {
 if (from < 0 || from > 1 || to < 0 || to > 1 || from == to) return;
 for (int ch = 0; ch < 2; ++ch) { split_[to][ch] = split_[from][ch]; treble_[to][ch] = treble_[from][ch]; }
 (to == 0 ? smoothGainA_ : smoothGainB_) = from == 0 ? smoothGainA_ : smoothGainB_;
 (to == 0 ? deckGainA_ : deckGainB_).store(1.0f, std::memory_order_relaxed);
 setActiveDeck(to);
}
void Mixer::setDeckGain(int deck, float gain) noexcept {
 const float value = std::clamp(gain, 0.0f, 8.0f);
 if (deck == 0) deckGainA_.store(value, std::memory_order_relaxed);
 else if (deck == 1) deckGainB_.store(value, std::memory_order_relaxed);
}
void Mixer::setDeckEq(int deck, float lowDb, float midDb, float highDb) noexcept {
  const float low = std::pow(10.0f, std::clamp(lowDb, -12.0f, 6.0f) / 20.0f);
  const float mid = std::pow(10.0f, std::clamp(midDb, -12.0f, 6.0f) / 20.0f);
  const float high = std::pow(10.0f, std::clamp(highDb, -12.0f, 6.0f) / 20.0f);
  if (deck == 0) { eqLowA_.store(low, std::memory_order_relaxed); eqMidA_.store(mid, std::memory_order_relaxed); eqHighA_.store(high, std::memory_order_relaxed); }
  else if (deck == 1) { eqLowB_.store(low, std::memory_order_relaxed); eqMidB_.store(mid, std::memory_order_relaxed); eqHighB_.store(high, std::memory_order_relaxed); }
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
 sampleRate_.store(rate, std::memory_order_relaxed);
 const double w0 = 2.0 * 3.14159265358979323846 * std::min(kBassCrossoverHz, 0.45 * static_cast<double>(rate)) / static_cast<double>(rate);
 const double cosW = std::cos(w0);
 const double alpha = std::sin(w0) / (2.0 * 0.70710678118654752440);
 const double a0 = 1.0 + alpha;
 lrLowB0_.store((1.0 - cosW) * 0.5 / a0, std::memory_order_relaxed);
 lrLowB1_.store((1.0 - cosW) / a0, std::memory_order_relaxed);
 lrLowB2_.store((1.0 - cosW) * 0.5 / a0, std::memory_order_relaxed);
 lrHighB0_.store((1.0 + cosW) * 0.5 / a0, std::memory_order_relaxed);
 lrHighB1_.store(-(1.0 + cosW) / a0, std::memory_order_relaxed);
 lrHighB2_.store((1.0 + cosW) * 0.5 / a0, std::memory_order_relaxed);
 lrA1_.store(-2.0 * cosW / a0, std::memory_order_relaxed);
 lrA2_.store((1.0 - alpha) / a0, std::memory_order_relaxed);
 const double tw = 2.0 * 3.14159265358979323846 * std::min(kTrebleCrossoverHz, 0.45 * static_cast<double>(rate)) / static_cast<double>(rate);
 const double tCos = std::cos(tw);
 const double tAlpha = std::sin(tw) / (2.0 * 0.70710678118654752440);
 const double ta0 = 1.0 + tAlpha;
 trLowB0_.store((1.0 - tCos) * 0.5 / ta0, std::memory_order_relaxed);
 trHighB0_.store((1.0 + tCos) * 0.5 / ta0, std::memory_order_relaxed);
 trA1_.store(-2.0 * tCos / ta0, std::memory_order_relaxed);
 trA2_.store((1.0 - tAlpha) / ta0, std::memory_order_relaxed);
 resetFilterState_.store(true, std::memory_order_release);
}
void Mixer::process(const float* a, const float* b, float* out, uint32_t frames, uint64_t outputFrameStart) noexcept {
 if (lrA1_.load(std::memory_order_relaxed) == 0.0 && lrA2_.load(std::memory_order_relaxed) == 0.0) {
  setSampleRate(static_cast<int32_t>(sampleRate_.load(std::memory_order_relaxed)));
 }
 const bool mix = active_.load(std::memory_order_acquire);
 const bool scheduled = scheduled_.load(std::memory_order_acquire);
 const float fixedProgress = progress_.load(std::memory_order_relaxed);
 const int selectedDeck = deck_.load(std::memory_order_acquire);
 const int outgoing = scheduled ? outgoingDeck_.load(std::memory_order_relaxed) : selectedDeck;
 const float deckEnabledA = mix ? 1.0f : (selectedDeck == 0 ? 1.0f : 0.0f);
 const float deckEnabledB = mix ? 1.0f : (selectedDeck == 1 ? 1.0f : 0.0f);
 const float normA = normalizationA_.load(std::memory_order_relaxed) * (mix ? 1.0f : deckGainA_.load(std::memory_order_relaxed));
 const float normB = normalizationB_.load(std::memory_order_relaxed) * (mix ? 1.0f : deckGainB_.load(std::memory_order_relaxed));
 const float master = masterGain_.load(std::memory_order_relaxed) * routeGain_.load(std::memory_order_relaxed) * globalGain_.load(std::memory_order_relaxed);
  const float eqLow[2] = {eqLowA_.load(std::memory_order_relaxed), eqLowB_.load(std::memory_order_relaxed)};
  const float eqMid[2] = {eqMidA_.load(std::memory_order_relaxed), eqMidB_.load(std::memory_order_relaxed)};
  const float eqHigh[2] = {eqHighA_.load(std::memory_order_relaxed), eqHighB_.load(std::memory_order_relaxed)};
 const uint64_t start = transitionStartFrame_.load(std::memory_order_relaxed);
 const uint64_t duration = std::max<uint64_t>(1, transitionDurationFrames_.load(std::memory_order_relaxed));
 const bool bassSwap = scheduled && bassSwap_.load(std::memory_order_relaxed);
 const uint64_t swapHalfRaw = bassSwapHalfWidthFrames_.load(std::memory_order_relaxed);
 const bool swapQuantized = swapHalfRaw > 0;
 const float swapHalfFrames = swapQuantized ? static_cast<float>(swapHalfRaw) : kBassSwapHalfWidth * static_cast<float>(duration);
 const float swapCenterFrames = swapQuantized ? static_cast<float>(bassSwapCenterFrames_.load(std::memory_order_relaxed)) : 0.5f * static_cast<float>(duration);
 const double lowB0 = lrLowB0_.load(std::memory_order_relaxed), lowB1 = lrLowB1_.load(std::memory_order_relaxed), lowB2 = lrLowB2_.load(std::memory_order_relaxed);
 const double highB0 = lrHighB0_.load(std::memory_order_relaxed), highB1 = lrHighB1_.load(std::memory_order_relaxed), highB2 = lrHighB2_.load(std::memory_order_relaxed);
 const double lrA1 = lrA1_.load(std::memory_order_relaxed), lrA2 = lrA2_.load(std::memory_order_relaxed);
 const double tl0 = trLowB0_.load(std::memory_order_relaxed), th0 = trHighB0_.load(std::memory_order_relaxed);
 const double ta1 = trA1_.load(std::memory_order_relaxed), ta2 = trA2_.load(std::memory_order_relaxed);
 const float midCenter = std::clamp(swapCenterFrames / static_cast<float>(duration), 0.35f, 0.65f);
 const float midHalf = std::min(kMidHalfWindow, kMidMaxHalfSeconds * sampleRate_.load(std::memory_order_relaxed) / static_cast<float>(duration));
 const bool vocalBlend = vocalBlend_.load(std::memory_order_acquire);
 const int curve = scheduled && !vocalBlend ? curve_.load(std::memory_order_acquire) : 0;
 if (resetFilterState_.exchange(false, std::memory_order_acq_rel)) {
  for (auto& deckSplit : split_) for (auto& s : deckSplit) s = LrSplit{};
  for (auto& deckSplit : treble_) for (auto& s : deckSplit) s = TrebleSplit{};
  for (auto& state : narrow_) { state.ic1[0] = state.ic1[1] = 0.0f; state.ic2[0] = state.ic2[1] = 0.0f; }
  for (auto& state : sweep_) { state.ic1[0] = state.ic1[1] = 0.0f; state.ic2[0] = state.ic2[1] = 0.0f; }
 }
 const float sampleRate = sampleRate_.load(std::memory_order_relaxed);
 const float targetA = normA * deckEnabledA;
 const float targetB = normB * deckEnabledB;
 if (smoothGainA_ < 0.0f) { smoothGainA_ = targetA; smoothGainB_ = targetB; smoothMaster_ = master; }
 const float gainCoef = 1.0f - std::exp(-1.0f / (kGainSmoothSeconds * std::max(sampleRate, 1.0f)));
 const int transitionProfile = scheduled ? transitionProfile_.load(std::memory_order_relaxed) : 0;
 const bool sweepOn = bassSwap && transitionProfile != 0 && transitionProfile <= 3;
 // 4~7：对拍滤波过渡。旧歌低通从高往低收，新歌高通从高往低放开。
 const bool closeOn = bassSwap && transitionProfile >= 4;
 SweepCoeff closeCoeff, openCoeff, narrowCoeff, widenCoeff;
 float closeWet = 0.0f;
 SweepCoeff outCoeff, inCoeff;
 float inWet = 0.0f;
 for (uint32_t frame = 0; frame < frames; ++frame) {
  float p = fixedProgress;
  if (scheduled) {
   const uint64_t absoluteFrame = outputFrameStart + frame;
   p = absoluteFrame <= start ? 0.0f : clamp01(static_cast<float>(absoluteFrame - start) / static_cast<float>(duration));
  }
  if (sweepOn && (frame & kSweepControlMask) == 0u) {
   const float outEndHz = transitionProfile == 1 ? 2800.0f : transitionProfile == 2 ? 5200.0f : 1800.0f;
   const float inStartHz = transitionProfile == 1 ? 1500.0f : transitionProfile == 2 ? 2400.0f : 1000.0f;
   const float sweepStart = transitionProfile == 1 ? 0.08f : transitionProfile == 2 ? 0.02f : 0.16f;
   const float sweepEnd = transitionProfile == 1 ? 0.78f : transitionProfile == 2 ? 0.62f : 0.88f;
   const float q = transitionProfile == 2 ? 0.9f : kSweepOutQ;
   const float sweep = smoothstep((p - sweepStart) / (sweepEnd - sweepStart));
   const float outHz = kSweepOutMinHz * std::pow(outEndHz / kSweepOutMinHz, std::pow(sweep, kSweepOutCurve));
   outCoeff = makeSweepCoeff(outHz, q, sampleRate);
   const float open = smoothstep((p - sweepStart) / (sweepEnd - sweepStart));
   const float inHz = inStartHz * std::pow((sampleRate * 0.45f) / inStartHz, open);
   inCoeff = makeSweepCoeff(inHz, kSweepInQ, sampleRate);
   inWet = 1.0f - smoothstep((p - sweepStart) / (sweepEnd - sweepStart));
  }
  if (closeOn && (frame & kSweepControlMask) == 0u) {
   const float from = transitionProfile == 4 ? 0.35f : transitionProfile == 7 ? 0.0f : 0.1f;
   const float to = transitionProfile == 4 ? 0.65f : transitionProfile == 7 ? 1.0f : 0.9f;
   const float x = ramp(p, from, to);
   const float top = sampleRate * 0.45f;
   closeCoeff = makeSweepCoeff(top * std::pow(250.0f / top, x), 0.8f, sampleRate);
   openCoeff = makeSweepCoeff(1200.0f * std::pow(20.0f / 1200.0f, x), 0.8f, sampleRate);
   // 6：扩展型，两边额外再收一端，旧歌从下往上收窄，新歌从上往下之外再由暗变亮。
   narrowCoeff = makeSweepCoeff(20.0f * std::pow(400.0f / 20.0f, x), 0.8f, sampleRate);
   widenCoeff = makeSweepCoeff(3000.0f * std::pow(top / 3000.0f, x), 0.8f, sampleRate);
   closeWet = ramp(p, 0.0f, 0.05f);
  }
  smoothGainA_ += (targetA - smoothGainA_) * gainCoef;
  smoothGainB_ += (targetB - smoothGainB_) * gainCoef;
  smoothMaster_ += (master - smoothMaster_) * gainCoef;
  const float shaped = p + (smoothstep(p) - p) * kFadeShape;
  float curveOut = 1.0f, curveIn = 0.0f;
  if (curve != 0) curveGains(curve, p, curveOut, curveIn);
  const float fadeOut = mix ? (curve != 0 ? curveOut : std::cos(shaped * kHalfPi)) : 1.0f;
  const float fadeIn = mix ? (curve != 0 ? curveIn : std::sin(shaped * kHalfPi)) : 0.0f;
  const float fadeGainA = outgoing == 0 ? fadeOut : fadeIn;
  const float fadeGainB = outgoing == 1 ? fadeOut : fadeIn;
  const float inA = fadeGainA * smoothGainA_;
  const float inB = fadeGainB * smoothGainB_;
  float bass[2] = {0.0f, 0.0f}, mid[2] = {0.0f, 0.0f}, treble[2] = {0.0f, 0.0f};
  if (bassSwap) {
   const int in = 1 - outgoing;
   const float elapsedFrames = p * static_cast<float>(duration);
   fadePair(elapsedFrames, swapCenterFrames - swapHalfFrames, swapCenterFrames + swapHalfFrames, bass[outgoing], bass[in]);
   if (vocalBlend) {
    float unused;
    fadePair(p, 0.05f, 0.35f, unused, mid[in]);
    fadePair(p, 0.65f, 0.95f, mid[outgoing], unused);
    const float power = mid[0] * mid[0] + mid[1] * mid[1];
    if (power > 1.4f) { const float k = std::sqrt(1.4f / power); mid[0] *= k; mid[1] *= k; }
   } else {
    fadePair(p, midCenter - midHalf, midCenter + midHalf, mid[outgoing], mid[in]);
   }
   fadePair(p, kTrebleFadeStart, kTrebleFadeEnd, treble[outgoing], treble[in]);
   if (curve != 0) {
    // 中高频跟过渡曲线走；低频仍单独交接，避免两条低音线叠在一起。
    mid[outgoing] = treble[outgoing] = curveOut;
    mid[in] = treble[in] = curveIn;
    if (curve == 1) {
     float lowOut, lowIn;
     fadePair(p, kLateBassStart, kLateBassEnd, lowOut, lowIn);
     bass[outgoing] = lowOut * curveOut;
     bass[in] = lowIn;
    }
   }
  }
  for (int channel = 0; channel < 2; ++channel) {
   const uint32_t index = frame * 2u + static_cast<uint32_t>(channel);
   float sampleA = a[index];
   float sampleB = b[index];
   if (sweepOn) {
    float lowA, highA, lowB, highB;
    SweepState& sa = sweep_[0];
    SweepState& sb = sweep_[1];
    if (outgoing == 0) {
     svfTick(sampleA, sa.ic1[channel], sa.ic2[channel], outCoeff, lowA, highA);
     svfTick(sampleB, sb.ic1[channel], sb.ic2[channel], inCoeff, lowB, highB);
     sampleA = highA;
     sampleB = sampleB + (lowB - sampleB) * inWet;
    } else {
     svfTick(sampleB, sb.ic1[channel], sb.ic2[channel], outCoeff, lowB, highB);
     svfTick(sampleA, sa.ic1[channel], sa.ic2[channel], inCoeff, lowA, highA);
     sampleB = highB;
     sampleA = sampleA + (lowA - sampleA) * inWet;
    }
   }
   if (closeOn) {
    const int in = 1 - outgoing;
    float& outSample = outgoing == 0 ? sampleA : sampleB;
    float& inSample = outgoing == 0 ? sampleB : sampleA;
    float low, high;
    float wet = outSample;
    svfTick(wet, sweep_[outgoing].ic1[channel], sweep_[outgoing].ic2[channel], closeCoeff, low, high);
    wet = low;
    if (transitionProfile == 6) {
     svfTick(wet, narrow_[outgoing].ic1[channel], narrow_[outgoing].ic2[channel], narrowCoeff, low, high);
     wet = high;
    }
    outSample += (wet - outSample) * closeWet;
    svfTick(inSample, sweep_[in].ic1[channel], sweep_[in].ic2[channel], openCoeff, low, high);
    inSample = high;
    if (transitionProfile == 6) {
     svfTick(inSample, narrow_[in].ic1[channel], narrow_[in].ic2[channel], widenCoeff, low, high);
     inSample = low;
    }
   }
   auto lrSplit = [&](float x, LrSplit& s, float& lowOut, float& highOut) {
    const double xd = static_cast<double>(x);
    const double l1 = biquadTick(xd, lowB0, lowB1, lowB2, lrA1, lrA2, s.low1.z1, s.low1.z2);
    lowOut = static_cast<float>(biquadTick(l1, lowB0, lowB1, lowB2, lrA1, lrA2, s.low2.z1, s.low2.z2));
    const double h1 = biquadTick(xd, highB0, highB1, highB2, lrA1, lrA2, s.high1.z1, s.high1.z2);
    highOut = static_cast<float>(biquadTick(h1, highB0, highB1, highB2, lrA1, lrA2, s.high2.z1, s.high2.z2));
   };
   auto threeBand = [&](float x, int deck, float& low, float& midOut, float& trebleOut) {
    float lowRaw, rest;
    lrSplit(x, split_[deck][channel], lowRaw, rest);
    TrebleSplit& t = treble_[deck][channel];
    const double m1 = biquadTick(rest, tl0, 2.0 * tl0, tl0, ta1, ta2, t.mid1.z1, t.mid1.z2);
    midOut = static_cast<float>(biquadTick(m1, tl0, 2.0 * tl0, tl0, ta1, ta2, t.mid2.z1, t.mid2.z2));
    const double h1 = biquadTick(rest, th0, -2.0 * th0, th0, ta1, ta2, t.high1.z1, t.high1.z2);
    trebleOut = static_cast<float>(biquadTick(h1, th0, -2.0 * th0, th0, ta1, ta2, t.high2.z1, t.high2.z2));
    low = static_cast<float>(biquadTick(lowRaw, ta2, ta1, 1.0, ta1, ta2, t.allpass.z1, t.allpass.z2));
   };
   float lowA, midA, trebleA, lowB, midB, trebleB;
   threeBand(sampleA, 0, lowA, midA, trebleA);
   threeBand(sampleB, 1, lowB, midB, trebleB);
    lowA *= eqLow[0]; midA *= eqMid[0]; trebleA *= eqHigh[0];
    lowB *= eqLow[1]; midB *= eqMid[1]; trebleB *= eqHigh[1];
   float mixed;
   if (bassSwap) {
    mixed = ((lowA * bass[0] + midA * mid[0] + trebleA * treble[0]) * smoothGainA_ +
             (lowB * bass[1] + midB * mid[1] + trebleB * treble[1]) * smoothGainB_) * smoothMaster_;
   } else {
    mixed = ((lowA + midA + trebleA) * inA + (lowB + midB + trebleB) * inB) * smoothMaster_;
   }
   out[index] = mixed;
  }
 }
}
}