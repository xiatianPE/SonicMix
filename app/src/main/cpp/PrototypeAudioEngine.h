#pragma once
#include <oboe/Oboe.h>
#include <array>
#include <atomic>
#include <cstdint>
#include <memory>
#include "PrototypeMixer.h"
#include "PrototypeGainLimiter.h"
namespace sonicmix::prototype {
class AudioEngine final:public oboe::AudioStreamDataCallback{
public:
 AudioEngine()=default; ~AudioEngine() override; bool start(); void stop();
 bool push(int deck,const float* pcm,uint32_t frames) noexcept; void clearDeck(int deck) noexcept;
 void setCrossfade(float p,bool active) noexcept{mixer_.setCrossfade(p,active);}
 void setActiveDeck(int d) noexcept{mixer_.setActiveDeck(d);}
 int32_t sampleRate() const noexcept;
 oboe::DataCallbackResult onAudioReady(oboe::AudioStream*,void*,int32_t) override;
 void metrics(float* out) noexcept; void counters(int64_t* out) noexcept; uint32_t bufferedFrames(int deck) const noexcept;
private:
 static constexpr uint32_t CAP=65536,MASK=CAP-1,MAX_CB=8192;
 struct Ring{std::array<float,CAP*2> data{};std::atomic<uint32_t>w{0},r{0},gen{0},ack{0};std::atomic<uint64_t>under{0};bool write(const float*,uint32_t) noexcept;void clear() noexcept{gen.fetch_add(1,std::memory_order_release);}void read(float*,uint32_t) noexcept;void serviceClear() noexcept;uint32_t available() const noexcept{return w.load(std::memory_order_acquire)-r.load(std::memory_order_acquire);}};
 std::shared_ptr<oboe::AudioStream> stream_; Ring decks_[2]; Mixer mixer_; GainLimiter limiter_;
 std::atomic<uint64_t> sumSqMicro_{0},samples_{0};std::atomic<float> peak_{0};
 std::array<float,MAX_CB*2>a_{},b_{},mix_{};
};}