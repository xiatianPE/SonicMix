#include "PrototypeGainLimiter.h"
#include <algorithm>
#include <cmath>
namespace sonicmix::prototype {
void GainLimiter::setParams(float ceilingDb,float kneeDb,float attackMs,float releaseMs) noexcept {
 ceilingLinear_.store(std::pow(10.f,std::clamp(ceilingDb,-12.f,0.f)/20.f),std::memory_order_relaxed);
 kneeDb_.store(std::clamp(kneeDb,0.f,6.f),std::memory_order_relaxed);
 attackMs_.store(std::clamp(attackMs,0.1f,10.f),std::memory_order_relaxed);
 releaseMs_.store(std::clamp(releaseMs,10.f,1000.f),std::memory_order_relaxed);
 resetRequested_.store(true,std::memory_order_release);
}
void GainLimiter::configure(int32_t rate) noexcept {
 activeRate_=rate;
 const float attack=attackMs_.load(std::memory_order_relaxed);
 look_=std::clamp<uint32_t>(static_cast<uint32_t>(std::lround(rate*attack*0.001f)),1u,MAX_LOOKAHEAD);
 delay_.fill(0.f);smooth_.fill(1.f);dqHead_=0;dqSize_=0;t_=0;prevMin_=1.f;sum_=static_cast<double>(look_);
}
void GainLimiter::process(float* samples,uint32_t count) noexcept {
 if(!samples)return;
 const int32_t rate=std::max<int32_t>(sampleRate_.load(std::memory_order_relaxed),8000);
 if(resetRequested_.exchange(false,std::memory_order_acq_rel)||rate!=activeRate_)configure(rate);
 const float ceiling=ceilingLinear_.load(std::memory_order_relaxed);
 const float kneeDb=kneeDb_.load(std::memory_order_relaxed);
 const bool enabled=enabled_.load(std::memory_order_relaxed);
 releaseCoef_=1.f-std::exp(-1.f/(releaseMs_.load(std::memory_order_relaxed)*0.001f*static_cast<float>(rate)));
 const uint32_t L=look_,frames=count/2;
 uint64_t hits=0;float maxDb=maxDb_.load(std::memory_order_relaxed);float chunkMinGain=1.f;
 for(uint32_t f=0;f<frames;f++){
  float l=samples[f*2],r=samples[f*2+1];
  if(!std::isfinite(l))l=0.f;
  if(!std::isfinite(r))r=0.f;
  const float peak=std::max(std::fabs(l),std::fabs(r));
  const float required=(enabled&&peak>ceiling)?ceiling/peak:1.f;
  // Expire before insertion so a full MAX_LOOKAHEAD deque never overwrites its head.
  while(dqSize_>0&&dqIdx_[dqHead_]+L<=t_){dqHead_=(dqHead_+1)%MAX_LOOKAHEAD;--dqSize_;}
  while(dqSize_>0){
   const uint32_t back=(dqHead_+dqSize_-1)%MAX_LOOKAHEAD;
   if(dqVal_[back]>=required)--dqSize_;else break;
  }
  const uint32_t slot=(dqHead_+dqSize_)%MAX_LOOKAHEAD;
  dqVal_[slot]=required;dqIdx_[slot]=t_;++dqSize_;
  const float windowMin=dqSize_>0?dqVal_[dqHead_]:1.f;
  const float limited=std::min(windowMin,prevMin_+(1.f-prevMin_)*releaseCoef_);
  prevMin_=limited;
  const uint32_t sm=static_cast<uint32_t>(t_%L);
  sum_+=static_cast<double>(limited)-static_cast<double>(smooth_[sm]);
  smooth_[sm]=limited;
  float gain=static_cast<float>(sum_/L);
  if(gain>1.f)gain=1.f;
  chunkMinGain=std::min(chunkMinGain,gain);
  const uint32_t w=sm*2;
  delay_[w]=l;delay_[w+1]=r;
  const uint32_t rd=((sm+1)%L)*2;
  float outL=delay_[rd]*gain,outR=delay_[rd+1]*gain;
  if(gain<0.9999f){++hits;maxDb=std::max(maxDb,-20.f*std::log10(std::max(gain,1.0e-6f)));}
  // kneeDb defines the width of the final smooth safety region below the nominal ceiling.
  const float kneeStart=ceiling*std::pow(10.f,-kneeDb/20.f);
  const float kneeRange=std::max(ceiling-kneeStart,1.0e-5f);
  const auto softLimit=[kneeStart,kneeRange](float value) noexcept {
   const float magnitude=std::fabs(value);
   if(magnitude<=kneeStart)return value;
   const float shaped=kneeStart+kneeRange*std::tanh((magnitude-kneeStart)/kneeRange);
   return std::copysign(shaped,value);
  };
  outL=softLimit(outL);outR=softLimit(outR);
  samples[f*2]=outL;samples[f*2+1]=outR;
  ++t_;
 }
 if(enabled)triggers_.fetch_add(hits,std::memory_order_relaxed);
 maxDb_.store(maxDb,std::memory_order_relaxed);
 float previous=minGainUi_.load(std::memory_order_relaxed);
 while(chunkMinGain<previous&&!minGainUi_.compare_exchange_weak(previous,chunkMinGain,std::memory_order_relaxed)){}
}
}
