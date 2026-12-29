#pragma once
#include <atomic>
#include <cstdint>

namespace sonicmix::prototype {
class Mixer final {
public:
 void setCrossfade(float p, bool active) noexcept;
 void setTransition(uint64_t startFrame, uint64_t durationFrames, int outgoingDeck, bool bassSwap,
                    uint64_t bassSwapCenterFrames = 0, uint64_t bassSwapHalfWidthFrames = 0,
                    int transitionProfile = 0) noexcept;
 void setActiveDeck(int deck) noexcept;
 // 只能在音频回调线程调用：无缝衔接时把滤波状态和增益交给下一个 Deck。
 void handoff(int from, int to) noexcept;
 // 双唱：过渡中段两首歌的中频（人声）同时保留。
 void setVocalBlend(bool enabled) noexcept { vocalBlend_.store(enabled, std::memory_order_release); }
 // 过渡曲线：0 默认，1 晚进场，2 顺着旧歌淡出接，3 安静前奏铺底，4 短交叠，5 原样叠放，6 尾音延续。
 void setCurve(int curve) noexcept { curve_.store(curve >= 0 && curve <= 6 ? curve : 0, std::memory_order_release); }
 bool isCrossfading() const noexcept { return active_.load(std::memory_order_acquire); }
 bool isScheduledTransition() const noexcept { return scheduled_.load(std::memory_order_acquire); }
 uint64_t transitionStartFrame() const noexcept { return transitionStartFrame_.load(std::memory_order_acquire); }
 int outgoingDeck() const noexcept { return outgoingDeck_.load(std::memory_order_acquire); }
 int activeDeck() const noexcept { return deck_.load(std::memory_order_acquire); }
 void setDeckGain(int deck, float gain) noexcept;
 void setDeckEq(int deck, float lowDb, float midDb, float highDb) noexcept;
 void setNormalizationGain(int deck, float gain) noexcept;
 void setMasterGain(float gain) noexcept;
 void setRouteGain(float gain) noexcept;
 void setGlobalGain(float gain) noexcept;
 void setSampleRate(int32_t sampleRate) noexcept;
 void process(const float* a, const float* b, float* out, uint32_t frames, uint64_t outputFrameStart) noexcept;
private:
 std::atomic<float> progress_{0}, deckGainA_{1}, deckGainB_{1};
 std::atomic<float> normalizationA_{1}, normalizationB_{1}, masterGain_{1}, routeGain_{1}, globalGain_{1};
 std::atomic<float> eqLowA_{1}, eqMidA_{1}, eqHighA_{1}, eqLowB_{1}, eqMidB_{1}, eqHighB_{1};
 std::atomic<bool> active_{false}, scheduled_{false}, bassSwap_{false};
 std::atomic<int> transitionProfile_{0};
 std::atomic<int> deck_{0}, outgoingDeck_{0};
 std::atomic<uint64_t> transitionStartFrame_{0}, transitionDurationFrames_{1};
 // 低频交接点（相对过渡起点的帧偏移）与半宽；半宽为 0 表示使用默认的“中点 ± 5%”。
 std::atomic<uint64_t> bassSwapCenterFrames_{0}, bassSwapHalfWidthFrames_{0};
 std::atomic<bool> resetFilterState_{false};
 // Linkwitz-Riley 4 阶（两级 Butterworth 二阶级联）分频系数；双精度，因为 200Hz / 192kHz 下的极点太贴近单位圆，单精度会失真。
 // 低通与高通共用 a1/a2，只有分子不同。由 setSampleRate 写入，音频线程每次 process 读一次。
 std::atomic<double> lrLowB0_{0.0}, lrLowB1_{0.0}, lrLowB2_{0.0};
 std::atomic<double> lrHighB0_{0.0}, lrHighB1_{0.0}, lrHighB2_{0.0};
 std::atomic<double> lrA1_{0.0}, lrA2_{0.0};
 std::atomic<bool> vocalBlend_{false};
 std::atomic<int> curve_{0};
 std::atomic<double> trLowB0_{0.0}, trHighB0_{0.0}, trA1_{0.0}, trA2_{0.0};
 std::atomic<float> sampleRate_{48000.0f};
 // 增益平滑状态（仅音频线程访问）：负数表示尚未初始化，第一次处理时直接取目标值。
 float smoothGainA_{-1.0f}, smoothGainB_{-1.0f}, smoothMaster_{-1.0f};
 // 打碟扫频用的状态变量滤波器（每个 Deck 一个，左右声道各一组状态），只在音频线程里访问。
 struct SweepState { float ic1[2]{0.0f, 0.0f}; float ic2[2]{0.0f, 0.0f}; };
 SweepState sweep_[2];
 SweepState narrow_[2];
 // 每个 Deck、每个声道一组 LR4 分频：两级低通 + 两级高通（转置直接 II 型，状态 z1/z2）。只在音频线程里访问。
 struct Biquad { double z1{0.0}, z2{0.0}; };
 struct LrSplit { Biquad low1, low2, high1, high2; };
 LrSplit split_[2][2];
 struct TrebleSplit { Biquad mid1, mid2, high1, high2, allpass; };
 TrebleSplit treble_[2][2];
};
}