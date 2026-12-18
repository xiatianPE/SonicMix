#include "PrototypeVirtualBass.h"
#include <algorithm>
#include <cmath>
namespace sonicmix::prototype {
namespace {
constexpr double kPi=3.14159265358979323846;
constexpr double kButterQ=0.70710678118654752;
constexpr double kDrive=3.0;      // pre-gain into the waveshaper
constexpr double kBias=0.35;      // asymmetry -> even harmonics (2nd) in addition to odd ones
constexpr float kMaxHarmonicGain=2.0f; // amount==1 -> harmonic gain (limiter downstream catches peaks)
}
void VirtualBass::Biquad::lowpass(double fs,double fc,double q) noexcept {
 const double w=2.0*kPi*fc/fs,c=std::cos(w),s=std::sin(w),alpha=s/(2.0*q),a0=1.0+alpha;
 b0=(1.0-c)*0.5/a0;b1=(1.0-c)/a0;b2=b0;a1=-2.0*c/a0;a2=(1.0-alpha)/a0;
}
void VirtualBass::Biquad::highpass(double fs,double fc,double q) noexcept {
 const double w=2.0*kPi*fc/fs,c=std::cos(w),s=std::sin(w),alpha=s/(2.0*q),a0=1.0+alpha;
 b0=(1.0+c)*0.5/a0;b1=-(1.0+c)/a0;b2=b0;a1=-2.0*c/a0;a2=(1.0-alpha)/a0;
}
void VirtualBass::setParams(bool enabled,float amount,float cutoffHz,float lowCutHz) noexcept {
 const float cutoff=std::clamp(std::isfinite(cutoffHz)?cutoffHz:120.f,60.f,250.f);
 const float lowCut=std::clamp(std::isfinite(lowCutHz)?lowCutHz:50.f,20.f,cutoff*0.8f);
 amount_.store(std::clamp(std::isfinite(amount)?amount:0.f,0.f,1.f),std::memory_order_relaxed);
 cutoffHz_.store(cutoff,std::memory_order_relaxed);
 lowCutHz_.store(lowCut,std::memory_order_relaxed);
 enabled_.store(enabled,std::memory_order_release);
}
void VirtualBass::clearState() noexcept {
 for(auto& f:extractLp_)f.clear();
 extractHp_.clear();dcBlock_.clear();harmHp_.clear();harmLp_.clear();
 for(auto& ch:protectHp_)for(auto& f:ch)f.clear();
}
void VirtualBass::configure(int32_t rate,float cutoff,float lowCut) noexcept {
 const double fs=rate;
 const double nyq=fs*0.45;
 const double fcCut=std::min<double>(cutoff,nyq),fcLow=std::min<double>(lowCut,nyq);
 for(auto& f:extractLp_)f.lowpass(fs,fcCut,kButterQ);
 extractHp_.highpass(fs,25.0,kButterQ);
 dcBlock_.highpass(fs,20.0,kButterQ);
 harmHp_.highpass(fs,std::min<double>(fcLow*1.5,nyq),kButterQ);
 harmLp_.lowpass(fs,std::min<double>(fcCut*3.0,nyq),kButterQ);
 for(auto& ch:protectHp_)for(auto& f:ch)f.highpass(fs,fcLow,kButterQ);
 // ~30 ms one-pole for wet / amount smoothing
 smoothCoef_=static_cast<float>(1.0-std::exp(-1.0/(0.030*fs)));
 activeRate_=rate;activeCutoff_=cutoff;activeLowCut_=lowCut;
}
void VirtualBass::process(float* io,uint32_t frames) noexcept {
 if(!io||!frames)return;
 const bool enabled=enabled_.load(std::memory_order_acquire);
 const int32_t rate=sampleRate_.load(std::memory_order_relaxed);
 if(rate<=0)return;
 if(resetRequested_.exchange(false,std::memory_order_acq_rel)){clearState();wet_=0.f;activeRate_=0;}
 // Fully off and faded out: zero cost, zero latency, bit-exact passthrough.
 if(!enabled&&wet_<=1e-4f){wet_=0.f;return;}
 const float cutoff=cutoffHz_.load(std::memory_order_relaxed),lowCut=lowCutHz_.load(std::memory_order_relaxed);
 if(rate!=activeRate_||cutoff!=activeCutoff_||lowCut!=activeLowCut_)configure(rate,cutoff,lowCut);
 const float wetTarget=enabled?1.f:0.f;
 const float amountTarget=amount_.load(std::memory_order_relaxed)*kMaxHarmonicGain;
 const double bias=kBias,biasOut=std::tanh(bias);
 for(uint32_t i=0;i<frames;i++){
  wet_+=(wetTarget-wet_)*smoothCoef_;
  amountSmooth_+=(amountTarget-amountSmooth_)*smoothCoef_;
  const double l=io[2*i],r=io[2*i+1];
  // 1) Bass band from the mono sum (low frequencies are effectively centred)
  double band=0.5*(l+r);
  band=extractLp_[1].run(extractLp_[0].run(band));
  band=extractHp_.run(band);
  // 2) Asymmetric waveshaper -> harmonics; DC removed afterwards
  double harm=std::tanh(kDrive*band+bias)-biasOut;
  harm=dcBlock_.run(harm);
  // 3) Keep only harmonics the speaker can actually reproduce
  harm=harmLp_.run(harmHp_.run(harm));
  const double add=harm*amountSmooth_;
  // 4) Protect the speaker: remove sub-bass from the original (two cascaded biquads, ~24 dB/oct)
  const double pl=protectHp_[0][1].run(protectHp_[0][0].run(l));
  const double pr=protectHp_[1][1].run(protectHp_[1][0].run(r));
  const double wl=pl+add,wr=pr+add;
  io[2*i]=static_cast<float>(l+(wl-l)*wet_);
  io[2*i+1]=static_cast<float>(r+(wr-r)*wet_);
 }
}
}
