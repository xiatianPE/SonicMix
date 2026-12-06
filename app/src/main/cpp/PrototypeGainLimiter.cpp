#include "PrototypeGainLimiter.h"
#include <algorithm>
#include <cmath>
#include <limits>
namespace sonicmix::prototype {
void GainLimiter::setParams(float ceilingDb,float,float,float) noexcept {
 const float linear=std::pow(10.f,std::clamp(ceilingDb,-12.f,0.f)/20.f);
 ceilingLinear_.store(linear,std::memory_order_relaxed);
}
void GainLimiter::process(float* samples,uint32_t count) noexcept {
 if(!samples)return;
 const float ceiling=ceilingLinear_.load(std::memory_order_relaxed);
 const bool enabled=enabled_.load(std::memory_order_relaxed);
 uint64_t hits=0;float maxDb=maxDb_.load(std::memory_order_relaxed);
 for(uint32_t i=0;i<count;i++){
  const float value=samples[i];
  if(!std::isfinite(value)){samples[i]=0.f;continue;}
  const float magnitude=std::fabs(value);
  if(magnitude>ceiling){
   ++hits;
   const float attenuation=20.f*std::log10(magnitude/ceiling);
   maxDb=std::max(maxDb,attenuation);
   // Keep a final safety ceiling even when the optional limiter is disabled.
   samples[i]=std::copysign(ceiling,value);
  }
 }
 if(enabled)triggers_.fetch_add(hits,std::memory_order_relaxed);
 maxDb_.store(maxDb,std::memory_order_relaxed);
}
}