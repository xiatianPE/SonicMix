#pragma once
#include <array>
#include <atomic>
#include <cstdint>
#include <memory>
#include <mutex>
#include "AudioOutput.h"
#include "PrototypeMixer.h"
#include "PrototypeGainLimiter.h"
#include "PrototypeVirtualBass.h"
namespace sonicmix::prototype {
class AudioEngine final {
public:
 AudioEngine() noexcept {
  // Keep the large zero-filled PCM buffers out of the packaged .data segment.
  // Explicit initialization preserves the previous zero-initialized behavior.
  for (auto& deck : decks_) deck.data.fill(0.0f);
  a_.fill(0.0f);
  b_.fill(0.0f);
  mix_.fill(0.0f);
 }
 ~AudioEngine();
 bool start(int32_t requestedSampleRate, int32_t deviceId = -1); bool startAAudio(int32_t requestedRate, int32_t deviceId = -1); bool startAudioTrack(int32_t sampleRate); void stop();
 bool push(int deck,const float* pcm,uint32_t frames) noexcept; void clearDeck(int deck) noexcept;
 void setCrossfade(float p,bool active) noexcept {mixer_.setCrossfade(p,active);}
 void setCrossfadeGains(float p,float gainA,float gainB,bool active) noexcept {mixer_.setCrossfadeGains(p,gainA,gainB,active);}
 void setTransition(uint64_t startFrame,uint64_t durationFrames,int outgoingDeck,bool bassSwap,uint64_t bassSwapCenterFrames=0,uint64_t bassSwapHalfWidthFrames=0) noexcept {mixer_.setTransition(startFrame,durationFrames,outgoingDeck,bassSwap,bassSwapCenterFrames,bassSwapHalfWidthFrames);}
 void setActiveDeck(int d) noexcept {mixer_.setActiveDeck(d);}
 // 无缝衔接：解码端 markEnd 表示整首已推完；armChain 指定紧接着播放的 Deck（-1 取消）。
 void setVocalBlend(bool enabled) noexcept {mixer_.setVocalBlend(enabled);}
 void markEnd(int deck) noexcept {if(deck>=0&&deck<2)decks_[deck].ended.store(true,std::memory_order_release);}
 void armChain(int deck) noexcept {chain_.store(deck==0||deck==1?deck:-1,std::memory_order_release);}
 int64_t takeChainFrame() noexcept {return chainFrame_.exchange(-1,std::memory_order_acq_rel);}
 void setDeckGain(int d,float g) noexcept {mixer_.setDeckGain(d,g);}
 void setDeckEq(int d,float lowDb,float midDb,float highDb) noexcept {mixer_.setDeckEq(d,lowDb,midDb,highDb);}
 void setNormalizationGain(int d,float g) noexcept {mixer_.setNormalizationGain(d,g);}
 void setMasterGain(float g) noexcept {mixer_.setMasterGain(g);}
 void setRouteGain(float g) noexcept {mixer_.setRouteGain(g);}
 void setGlobalGain(float g) noexcept {mixer_.setGlobalGain(g);}
 void setLimiterParams(float ceiling,float knee,float attack,float release) noexcept {limiter_.setParams(ceiling,knee,attack,release);}
 void setLimiterEnabled(bool enabled) noexcept {limiter_.setEnabled(enabled);}
 void setVirtualBass(bool enabled,float amount,float cutoffHz,float lowCutHz) noexcept {virtualBass_.setParams(enabled,amount,cutoffHz,lowCutHz);}
 void setPaused(bool p) noexcept {paused_.store(p,std::memory_order_release);}
 void setBluetoothOutput(bool enabled) noexcept;
 bool isStarted() const noexcept;
 int32_t sampleRate() const noexcept; int64_t outputFrames() const noexcept {return static_cast<int64_t>(outputFrames_.load(std::memory_order_acquire));}
 bool hasOutputError() const noexcept;
 int32_t latencyFrames() const noexcept; int32_t outputDeviceId() const noexcept; void render(float* output,int32_t frames) noexcept;
 void metrics(float* output) noexcept; void counters(int64_t* output) noexcept;
 float takeLimiterMinGainForUi() noexcept { return limiter_.takeMinGainForUi(); }
 uint32_t bufferedFrames(int deck) const noexcept;
private:
 static constexpr uint32_t CAP=131072,MASK=CAP-1,MAX_CB=8192;
 struct Ring {
  std::array<float,CAP*2> data;std::atomic<uint32_t>w{0},r{0},gen{0},ack{0};std::atomic<uint64_t>under{0};std::atomic<bool>ended{false};
  bool write(const float*,uint32_t) noexcept;void clear() noexcept {ended.store(false,std::memory_order_release);gen.fetch_add(1,std::memory_order_release);}
  void read(float*,uint32_t) noexcept;void serviceClear() noexcept;
  uint32_t available() const noexcept{return w.load(std::memory_order_acquire)-r.load(std::memory_order_acquire);}
 };
 static void pullThunk(void*,float*,int32_t) noexcept;
 mutable std::mutex outputMutex_;
 std::unique_ptr<sonicmix::audio::AudioOutput> output_;
 std::atomic<int32_t>sampleRate_{0};std::atomic<bool>paused_{true},bluetoothOutput_{false};
 std::atomic<uint64_t>outputFrames_{0},sumSqMicro_{0},samples_{0};std::atomic<float>peak_{0};
 std::atomic<int>chain_{-1};std::atomic<int64_t>chainFrame_{-1};
 Ring decks_[2];Mixer mixer_;VirtualBass virtualBass_;GainLimiter limiter_;
 std::array<float,MAX_CB*2>a_,b_,mix_;
};
}