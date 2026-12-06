#include "PrototypeGainLimiter.h"
#include <algorithm>
#include <cmath>
namespace sonicmix::prototype {
void GainLimiter::process(float* s,uint32_t n) noexcept {
 uint64_t hits=0; float maxDb=maxDb_.load(std::memory_order_relaxed);
 for(uint32_t i=0;i<n;i++){float v=s[i]; if(!std::isfinite(v)){s[i]=0;continue;} float a=std::fabs(v);
 if(a>1.f){++hits;maxDb=std::max(maxDb,20.f*std::log10(a));s[i]=std::copysign(1.f,v);}}
 triggers_.fetch_add(hits,std::memory_order_relaxed); maxDb_.store(maxDb,std::memory_order_relaxed);
}}