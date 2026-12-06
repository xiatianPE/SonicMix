#pragma once
#include <array>
#include <atomic>
#include <cstdint>
namespace sonicmix::prototype {
/**
 * Stereo-linked look-ahead peak limiter (real-time safe: no locks, no allocation).
 *
 * Gain = moving average (over the look-ahead window) of a release-limited sliding minimum of the
 * required gain. That guarantees gain <= ceiling/peak at every sample while keeping the gain curve
 * continuous, so peaks are turned down smoothly instead of being flattened by a hard clip.
 * A soft safety stage after the gain only touches float rounding / inter-sample overshoot.
 */
class GainLimiter final {
public:
 /** `count` is the number of interleaved samples (frames * 2). Audio thread only. */
 void process(float* samples,uint32_t count) noexcept;
 void setParams(float ceilingDb,float kneeDb,float attackMs,float releaseMs) noexcept;
 void setSampleRate(int32_t rate) noexcept {sampleRate_.store(rate,std::memory_order_relaxed);}
 void setEnabled(bool enabled) noexcept {enabled_.store(enabled,std::memory_order_relaxed);}
 void reset() noexcept {triggers_.store(0,std::memory_order_relaxed);maxDb_.store(0.f,std::memory_order_relaxed);resetRequested_.store(true,std::memory_order_release);}
 uint64_t triggers() const noexcept{return triggers_.load(std::memory_order_relaxed);}
 float maxAttenuationDb() const noexcept{return maxDb_.load(std::memory_order_relaxed);}
private:
 static constexpr uint32_t MAX_LOOKAHEAD=2048; // frames; 5 ms is 960 frames at 192 kHz
 void configure(int32_t rate) noexcept;
 std::atomic<uint64_t> triggers_{0};
 std::atomic<float> maxDb_{0},ceilingLinear_{0.8912509f},releaseMs_{80.f};
 std::atomic<bool> enabled_{true},resetRequested_{true};
 std::atomic<int32_t> sampleRate_{48000};
 // Audio-thread-only state.
 int32_t activeRate_=0;uint32_t look_=1;uint64_t t_=0;float releaseCoef_=0.f,prevMin_=1.f;double sum_=0.0;
 std::array<float,MAX_LOOKAHEAD*2> delay_{};
 std::array<float,MAX_LOOKAHEAD> smooth_{};
 std::array<float,MAX_LOOKAHEAD> dqVal_{};std::array<uint64_t,MAX_LOOKAHEAD> dqIdx_{};
 uint32_t dqHead_=0,dqSize_=0;
};
}
