#include "PrototypeMixer.h"
#include <algorithm>
#include <cmath>

namespace sonicmix::prototype {
namespace {
constexpr float kHalfPi = 1.57079632679489661923f;
constexpr float kPi = 3.14159265358979323846f;
// 低频交接窗口的一半宽度（占整段过渡的比例）：0.05 = 中点前后各 5%，共 10%。
constexpr float kBassSwapHalfWidth = 0.05f;
// 淡入淡出曲线整形：0 = 原来的线性进度（等功率），1 = 完全 smoothstep。
// 整形后新歌的进入和旧歌的退出两端更缓、中段稍快，起点和终点不会有“突然出现 / 突然消失”的棱角。
constexpr float kFadeShape = 0.6f;
// 增益平滑时间常数（秒）：把音量、归一化、路由增益等任何突变抹成几毫秒的渐变，避免咔哒声和阶梯感。
constexpr float kGainSmoothSeconds = 0.004f;
// ───────── 打碟风格的滤波扫频（仅在节拍对齐的过渡里启用） ─────────
// 旧歌：高通滤波器带共振从 25Hz 指数扫到 kSweepOutMaxHz，声音像被“抽走”；
//       扫频曲线取 p^kSweepOutCurve，前半程变化慢，低频留到中点交接前再退出。
// 新歌：低通滤波器从 kSweepInStartHz 打开到全频段，到 kSweepInOpenAt 之后完全旁路。
// 打碟扫频效果开关：默认关闭（扫频会让人明显听出“在过渡”，与“无感过渡”的目标相反）。
constexpr bool kDjSweepEnabled = false;
constexpr float kSweepOutMinHz = 25.0f;
constexpr float kSweepOutMaxHz = 3500.0f;
constexpr float kSweepOutCurve = 1.6f;
constexpr float kSweepOutQ = 1.25f;
constexpr float kSweepInStartHz = 2200.0f;
constexpr float kSweepInOpenAt = 0.60f;
constexpr float kSweepInQ = 0.8f;
// 低频分频点（Hz）。低频交接用 Linkwitz-Riley 24 dB/oct 分频：两段在分频点各 -6 dB、同相，相加幅度响应平直；
// 旧歌的低频退出后，100Hz 附近的底鼓能压到约 -25 dB（原来的一阶分频只有 -7 dB），两个底鼓不会再叠在一起。
// 想把底鼓更多留给新歌就调高（如 250），想让旧歌保留更多贝斯躯体就调低（如 150）。
constexpr double kBassCrossoverHz = 200.0;
// 转置直接 II 型二阶节，双精度。
inline double biquadTick(double x, double b0, double b1, double b2, double a1, double a2, double& z1, double& z2) noexcept {
 const double y = b0 * x + z1;
 z1 = b1 * x - a1 * y + z2;
 z2 = b2 * x - a2 * y;
 return y;
}
constexpr uint32_t kSweepControlMask = 15u;  // 每 16 帧更新一次滤波系数，避免逐采样算 tan()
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
// TPT 状态变量滤波器单步：同时给出低通与高通输出。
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
}

void Mixer::setCrossfade(float p, bool active) noexcept {
 scheduled_.store(false, std::memory_order_release);
 progress_.store(clamp01(p), std::memory_order_relaxed);
 active_.store(active, std::memory_order_release);
}
void Mixer::setTransition(uint64_t startFrame, uint64_t durationFrames, int outgoingDeck, bool bassSwap,
                          uint64_t bassSwapCenterFrames, uint64_t bassSwapHalfWidthFrames) noexcept {
 outgoingDeck = outgoingDeck == 1 ? 1 : 0;
 bassSwapCenterFrames_.store(bassSwapCenterFrames, std::memory_order_relaxed);
 bassSwapHalfWidthFrames_.store(bassSwapHalfWidthFrames, std::memory_order_relaxed);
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
 sampleRate_.store(rate, std::memory_order_relaxed);
 // 二阶 Butterworth（Q = 1/√2）双线性变换系数；LR4 = 把它级联两次。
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
 resetFilterState_.store(true, std::memory_order_release);
}
void Mixer::process(const float* a, const float* b, float* out, uint32_t frames, uint64_t outputFrameStart) noexcept {
 // 分频系数默认全零会让两路都输出静音；没人调过 setSampleRate 时先按当前采样率（默认 48k）补算一次。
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
 const float master = masterGain_.load(std::memory_order_relaxed) *
                      routeGain_.load(std::memory_order_relaxed) *
                      globalGain_.load(std::memory_order_relaxed);
 const uint64_t start = transitionStartFrame_.load(std::memory_order_relaxed);
 const uint64_t duration = std::max<uint64_t>(1, transitionDurationFrames_.load(std::memory_order_relaxed));
 const bool bassSwap = scheduled && bassSwap_.load(std::memory_order_relaxed);
 // 低频交接窗口：调用方给出落在下拍上的中心与半宽（帧）时精确卡点；否则退回“中点 ± 5%”。
 const uint64_t swapHalfRaw = bassSwapHalfWidthFrames_.load(std::memory_order_relaxed);
 const bool swapQuantized = swapHalfRaw > 0;
 const float swapHalfFrames = swapQuantized ? static_cast<float>(swapHalfRaw) : kBassSwapHalfWidth * static_cast<float>(duration);
 const float swapCenterFrames = swapQuantized ? static_cast<float>(bassSwapCenterFrames_.load(std::memory_order_relaxed))
                                              : 0.5f * static_cast<float>(duration);
 const double lowB0 = lrLowB0_.load(std::memory_order_relaxed), lowB1 = lrLowB1_.load(std::memory_order_relaxed), lowB2 = lrLowB2_.load(std::memory_order_relaxed);
 const double highB0 = lrHighB0_.load(std::memory_order_relaxed), highB1 = lrHighB1_.load(std::memory_order_relaxed), highB2 = lrHighB2_.load(std::memory_order_relaxed);
 const double lrA1 = lrA1_.load(std::memory_order_relaxed), lrA2 = lrA2_.load(std::memory_order_relaxed);
 if (resetFilterState_.exchange(false, std::memory_order_acq_rel)) {
  for (auto& deckSplit : split_) for (auto& s : deckSplit) s = LrSplit{};
  for (auto& state : sweep_) { state.ic1[0] = state.ic1[1] = 0.0f; state.ic2[0] = state.ic2[1] = 0.0f; }
 }
 const float sampleRate = sampleRate_.load(std::memory_order_relaxed);
 const float targetA = normA * deckEnabledA;
 const float targetB = normB * deckEnabledB;
 if (smoothGainA_ < 0.0f) { smoothGainA_ = targetA; smoothGainB_ = targetB; smoothMaster_ = master; }
 const float gainCoef = 1.0f - std::exp(-1.0f / (kGainSmoothSeconds * std::max(sampleRate, 1.0f)));
 const bool sweepOn = kDjSweepEnabled && bassSwap;  // bassSwap 现在对所有过渡都为 true，不再代表节拍可信；扫频默认由 kDjSweepEnabled 关闭
 SweepCoeff outCoeff, inCoeff;
 float inWet = 0.0f;

 for (uint32_t frame = 0; frame < frames; ++frame) {
  float p = fixedProgress;
  if (scheduled) {
   const uint64_t absoluteFrame = outputFrameStart + frame;
   p = absoluteFrame <= start ? 0.0f :
       clamp01(static_cast<float>(absoluteFrame - start) / static_cast<float>(duration));
  }
  if (sweepOn && (frame & kSweepControlMask) == 0u) {
   const float outHz = kSweepOutMinHz * std::pow(kSweepOutMaxHz / kSweepOutMinHz, std::pow(p, kSweepOutCurve));
   outCoeff = makeSweepCoeff(outHz, kSweepOutQ, sampleRate);
   const float open = smoothstep(p / kSweepInOpenAt);
   const float inHz = kSweepInStartHz * std::pow((sampleRate * 0.45f) / kSweepInStartHz, open);
   inCoeff = makeSweepCoeff(inHz, kSweepInQ, sampleRate);
   inWet = 1.0f - smoothstep((p - 0.25f) / (kSweepInOpenAt - 0.25f));  // 到 kSweepInOpenAt 时完全旁路
  }
  smoothGainA_ += (targetA - smoothGainA_) * gainCoef;
  smoothGainB_ += (targetB - smoothGainB_) * gainCoef;
  smoothMaster_ += (master - smoothMaster_) * gainCoef;
  const float shaped = p + (smoothstep(p) - p) * kFadeShape;
  const float fadeOut = mix ? std::cos(shaped * kHalfPi) : 1.0f;
  const float fadeIn = mix ? std::sin(shaped * kHalfPi) : 0.0f;
  const float fadeGainA = outgoing == 0 ? fadeOut : fadeIn;
  const float fadeGainB = outgoing == 1 ? fadeOut : fadeIn;
  const float inA = fadeGainA * smoothGainA_;
  const float inB = fadeGainB * smoothGainB_;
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
     sampleA = highA;                                   // 旧歌：高通扫频
     sampleB = sampleB + (lowB - sampleB) * inWet;      // 新歌：低通逐渐打开
    } else {
     svfTick(sampleB, sb.ic1[channel], sb.ic2[channel], outCoeff, lowB, highB);
     svfTick(sampleA, sa.ic1[channel], sa.ic2[channel], inCoeff, lowA, highA);
     sampleB = highB;
     sampleA = sampleA + (lowA - sampleA) * inWet;
    }
   }
   // 两个 Deck 始终跑 LR4 分频（滤波状态一直是热的，过渡开始 / 结束时不会有冷启动的瞬态）。
   // 低通 + 高通相加是全通：幅度平直，只有相位旋转（200Hz 处约 -180°，群延迟几毫秒），所以不分过渡与否都走这一条路径，
   // 否则在“原始信号”和“全通后的信号”之间切换会在过渡首尾各咔哒一下。
   auto lrSplit = [&](float x, LrSplit& s, float& lowOut, float& highOut) {
    const double xd = static_cast<double>(x);
    const double l1 = biquadTick(xd, lowB0, lowB1, lowB2, lrA1, lrA2, s.low1.z1, s.low1.z2);
    lowOut = static_cast<float>(biquadTick(l1, lowB0, lowB1, lowB2, lrA1, lrA2, s.low2.z1, s.low2.z2));
    const double h1 = biquadTick(xd, highB0, highB1, highB2, lrA1, lrA2, s.high1.z1, s.high1.z2);
    highOut = static_cast<float>(biquadTick(h1, highB0, highB1, highB2, lrA1, lrA2, s.high2.z1, s.high2.z2));
   };
   float lowA, highA, lowB, highB;
   lrSplit(sampleA, split_[0][channel], lowA, highA);
   lrSplit(sampleB, split_[1][channel], lowB, highB);
   float mixed;
   if (bassSwap) {
    // 低频交接：在 bassSwapCenter 前后各半宽的范围内，用 smoothstep 整形后的等功率曲线交接，
    // 旧歌低频平滑退出、新歌低频平滑进入，总能量保持恒定。
    const float elapsedFrames = p * static_cast<float>(duration);
    const float bassX = smoothstep((elapsedFrames - (swapCenterFrames - swapHalfFrames)) / (2.0f * swapHalfFrames));
    const float bassOut = std::cos(bassX * kHalfPi);
    const float bassIn = std::sin(bassX * kHalfPi);
    const float bassA = outgoing == 0 ? bassOut : bassIn;
    const float bassB = outgoing == 1 ? bassOut : bassIn;
    const float gainA = smoothGainA_;
    const float gainB = smoothGainB_;
    mixed = ((highA * fadeGainA + lowA * bassA) * gainA +
             (highB * fadeGainB + lowB * bassB) * gainB) * smoothMaster_;
   } else {
    mixed = ((lowA + highA) * inA + (lowB + highB) * inB) * smoothMaster_;
   }
   out[index] = mixed;
  }
 }
}
}
