#include "PrototypeMixer.h"
#include <algorithm>
#include <cmath>
namespace sonicmix::prototype {
void Mixer::setCrossfade(float p,bool active) noexcept {
 progress_.store(std::clamp(p,0.f,1.f),std::memory_order_relaxed);
 active_.store(active,std::memory_order_release);
}
void Mixer::setActiveDeck(int deck) noexcept {if(deck==0||deck==1)deck_.store(deck,std::memory_order_release);}
void Mixer::setDeckGain(int deck,float gain) noexcept {
 const float v=std::clamp(gain,0.f,8.f);
 if(deck==0)deckGainA_.store(v,std::memory_order_relaxed);else if(deck==1)deckGainB_.store(v,std::memory_order_relaxed);
}
void Mixer::setNormalizationGain(int deck,float gain) noexcept {
 const float v=std::clamp(gain,0.f,64.f);
 if(deck==0)normalizationA_.store(v,std::memory_order_relaxed);else if(deck==1)normalizationB_.store(v,std::memory_order_relaxed);
}
void Mixer::setMasterGain(float gain) noexcept {masterGain_.store(std::clamp(gain,0.f,8.f),std::memory_order_relaxed);}
void Mixer::setRouteGain(float gain) noexcept {routeGain_.store(std::clamp(gain,0.f,8.f),std::memory_order_relaxed);}
void Mixer::setGlobalGain(float gain) noexcept {globalGain_.store(std::clamp(gain,0.f,8.f),std::memory_order_relaxed);}
void Mixer::process(const float* a,const float* b,float* out,uint32_t frames) const noexcept {
 const bool mix=active_.load(std::memory_order_acquire);const float p=progress_.load(std::memory_order_relaxed);
 const int deck=deck_.load(std::memory_order_acquire);
 const float deckGainA=mix?1.f:deckGainA_.load(std::memory_order_relaxed);
 const float deckGainB=mix?1.f:deckGainB_.load(std::memory_order_relaxed);
 const float ga=(mix?std::cos(p*1.57079632679f):(deck==0?1.f:0.f))*deckGainA*normalizationA_.load(std::memory_order_relaxed);
 const float gb=(mix?std::sin(p*1.57079632679f):(deck==1?1.f:0.f))*deckGainB*normalizationB_.load(std::memory_order_relaxed);
 const float master=masterGain_.load(std::memory_order_relaxed)*routeGain_.load(std::memory_order_relaxed)*globalGain_.load(std::memory_order_relaxed);
 for(uint32_t i=0;i<frames*2;i++)out[i]=(a[i]*ga+b[i]*gb)*master;
}
}