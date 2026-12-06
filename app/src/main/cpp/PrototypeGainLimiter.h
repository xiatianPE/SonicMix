#pragma once
#include <atomic>
#include <cstdint>
namespace sonicmix::prototype {
class GainLimiter final {
public: void process(float* samples,uint32_t count) noexcept;
 void reset() noexcept { triggers_.store(0,std::memory_order_relaxed); maxDb_.store(0.f,std::memory_order_relaxed); }
 uint64_t triggers() const noexcept{return triggers_.load(std::memory_order_relaxed);}
 float maxAttenuationDb() const noexcept{return maxDb_.load(std::memory_order_relaxed);}
private: std::atomic<uint64_t> triggers_{0}; std::atomic<float> maxDb_{0};
};}