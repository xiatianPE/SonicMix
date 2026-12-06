#pragma once
#include <atomic>
#include <cstdint>
namespace sonicmix::prototype {
class Mixer final {
public:
 void setCrossfade(float p,bool active) noexcept;
 void setActiveDeck(int deck) noexcept;
 void process(const float* a,const float* b,float* out,uint32_t frames) const noexcept;
private:
 std::atomic<float> progress_{0}; std::atomic<bool> active_{false}; std::atomic<int> deck_{0};
};}