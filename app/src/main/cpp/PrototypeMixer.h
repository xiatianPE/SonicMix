#pragma once
#include <atomic>
#include <cstdint>

namespace sonicmix::prototype {
class Mixer final {
public:
 void setCrossfade(float p, bool active) noexcept;
 void setTransition(uint64_t startFrame, uint64_t durationFrames, int outgoingDeck, bool bassSwap,
                    uint64_t bassSwapCenterFrames = 0, uint64_t bassSwapHalfWidthFrames = 0) noexcept;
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
 // 低频交接点（相对过渡起点的帧偏移）与半宽；半宽为 0 表示使用默认的“中点 ± 5%”。
 std::atomic<uint64_t> bassSwapCenterFrames_{0}, bassSwapHalfWidthFrames_{0};
 std::atomic<bool> resetFilterState_{false};
 std::atomic<float> lowpassAlpha_{0.0f};
 std::atomic<float> sampleRate_{48000.0f};
 // 增益平滑状态（仅音频线程访问）：负数表示尚未初始化，第一次处理时直接取目标值。
 float smoothGainA_{-1.0f}, smoothGainB_{-1.0f}, smoothMaster_{-1.0f};
 // 打碟扫频用的状态变量滤波器（每个 Deck 一个，左右声道各一组状态），只在音频线程里访问。
 struct SweepState { float ic1[2]{0.0f, 0.0f}; float ic2[2]{0.0f, 0.0f}; };
 SweepState sweep_[2];
 float lowpassA_[2]{0.0f, 0.0f};
 float lowpassB_[2]{0.0f, 0.0f};
};
}
