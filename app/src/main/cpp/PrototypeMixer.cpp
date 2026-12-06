#include "PrototypeMixer.h"
#include <algorithm>
#include <cmath>
namespace sonicmix::prototype {
void Mixer::setCrossfade(float p,bool a) noexcept { progress_.store(std::clamp(p,0.f,1.f),std::memory_order_relaxed); active_.store(a,std::memory_order_release); }
void Mixer::setActiveDeck(int d) noexcept { if(d==0||d==1) deck_.store(d,std::memory_order_release); }
void Mixer::process(const float* a,const float* b,float* o,uint32_t n) const noexcept {
 const bool mix=active_.load(std::memory_order_acquire); const float p=progress_.load(std::memory_order_relaxed); const int d=deck_.load(std::memory_order_acquire);
 const float ga=mix?std::cos(p*1.57079632679f):(d==0?1.f:0.f), gb=mix?std::sin(p*1.57079632679f):(d==1?1.f:0.f);
 for(uint32_t i=0;i<n*2;i++) o[i]=a[i]*ga+b[i]*gb;
}}