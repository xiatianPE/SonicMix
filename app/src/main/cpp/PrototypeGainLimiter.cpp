#include "PrototypeGainLimiter.h"
#include <algorithm>
#include <cmath>
namespace sonicmix::prototype {
void GainLimiter::setParams(float ceilingDb,float,float,float releaseMs) noexcept {
 ceilingLinear_.store(std::pow(10.f,std::clamp(ceilingDb,-12.f,0.f)/20.f),std::memory_order_relaxed);
 releaseMs_.store(std::clamp(releaseMs,10.f,1000.f),std::memory_order_relaxed);
}
void GainLimiter::configure(int32_t rate) noexcept {
 activeRate_=rate;
 look_=std::clamp<uint32_t>(static_cast<uint32_t>(std::lround(rate*0.005)),1u,MAX_LOOKAHEAD);
 delay_.fill(0.f);smooth_.fill(1.f);dqHead_=0;dqSize_=0;t_=0;prevMin_=1.f;sum_=static_cast<double>(look_);
}
void GainLimiter::process(float* samples,uint32_t count) noexcept {
 if(!samples)return;
 const int32_t rate=std::max<int32_t>(sampleRate_.load(std::memory_order_relaxed),8000);
 if(resetRequested_.exchange(false,std::memory_order_acq_rel)||rate!=activeRate_)configure(rate);
 const float ceiling=ceilingLinear_.load(std::memory_order_relaxed);
 const bool enabled=enabled_.load(std::memory_order_relaxed);
 releaseCoef_=1.f-std::exp(-1.f/(releaseMs_.load(std::memory_order_relaxed)*0.001f*static_cast<float>(rate)));
 const uint32_t L=look_,frames=count/2;
 const float start=ceiling*0.999f,range=std::max(ceiling-start,1.0e-5f);
 uint64_t hits=0;float maxDb=maxDb_.load(std::memory_order_relaxed);
 for(uint32_t f=0;f<frames;f++){
  float l=samples[f*2],r=samples[f*2+1];
  if(!std::isfinite(l))l=0.f;
  if(!std::isfinite(r))r=0.f;
  const float peak=std::max(std::fabs(l),std::fabs(r));
  const float required=(enabled&&peak>ceiling)?ceiling/peak:1.f;
  // Sliding minimum of the required gain over the last L frames (monotonic deque).
  while(dqSize_>0){
   const uint32_t back=(dqHead_+dqSize_-1)%MAX_LOOKAHEAD;
   if(dqVal_[back]>=required)--dqSize_;else break;
  }
  const uint32_t slot=(dqHead_+dqSize_)%MAX_LOOKAHEAD;
  dqVal_[slot]=required;dqIdx_[slot]=t_;++dqSize_;
  while(dqSize_>0&&dqIdx_[dqHead_]+L<=t_){dqHead_=(dqHead_+1)%MAX_LOOKAHEAD;--dqSize_;}
  const float windowMin=dqVal_[dqHead_];
  // Gain may fall instantly but only rises at the release rate.
  const float limited=std::min(windowMin,prevMin_+(1.f-prevMin_)*releaseCoef_);
  prevMin_=limited;
  // Moving average over the look-ahead window smooths the attack (no gain steps).
  const uint32_t sm=static_cast<uint32_t>(t_%L);
  sum_+=static_cast<double>(limited)-static_cast<double>(smooth_[sm]);
  smooth_[sm]=limited;
  float gain=static_cast<float>(sum_/L);
  if(gain>1.f)gain=1.f;
  // Delay line: write the new frame, then read the frame that is L-1 frames old.
  const uint32_t w=sm*2;
  delay_[w]=l;delay_[w+1]=r;
  const uint32_t rd=((sm+1)%L)*2;
  float outL=delay_[rd]*gain,outR=delay_[rd+1]*gain;
  if(gain<0.9999f){++hits;maxDb=std::max(maxDb,-20.f*std::log10(std::max(gain,1.0e-6f)));}
  // Safety stage: identity below the ceiling, smooth tanh knee above it (never a hard clip).
  const float aL=std::fabs(outL),aR=std::fabs(outR);
  if(aL>start){const float y=start+range*std::tanh((aL-start)/range);outL=std::copysign(y,outL);}
  if(aR>start){const float y=start+range*std::tanh((aR-start)/range);outR=std::copysign(y,outR);}
  samples[f*2]=outL;samples[f*2+1]=outR;
  ++t_;
 }
 if(enabled)triggers_.fetch_add(hits,std::memory_order_relaxed);
 maxDb_.store(maxDb,std::memory_order_relaxed);
}
}
