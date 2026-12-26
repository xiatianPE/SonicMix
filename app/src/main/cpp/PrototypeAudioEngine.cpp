#include "PrototypeAudioEngine.h"
#include "OboeAudioOutput.h"
#include "AAudioOutput.h"
#include <algorithm>
#include <cmath>
#include <new>
#include <mutex>
namespace sonicmix::prototype {
bool AudioEngine::Ring::write(const float* source,uint32_t frames) noexcept {
 if(!source||!frames||frames>CAP)return false;
 const uint32_t generation=gen.load(std::memory_order_acquire);
 if(generation!=ack.load(std::memory_order_acquire))return false;
 const uint32_t write=w.load(std::memory_order_relaxed),read=r.load(std::memory_order_acquire);
 if(frames>CAP-(write-read))return false;
 const uint32_t offset=(write&MASK)*2,count=frames*2,first=std::min(count,CAP*2-offset);
 std::copy_n(source,first,data.data()+offset);
 if(first<count)std::copy_n(source+first,count-first,data.data());
 if(gen.load(std::memory_order_acquire)!=generation)return false;
 w.store(write+frames,std::memory_order_release);
 if(gen.load(std::memory_order_acquire)!=generation){gen.fetch_add(1,std::memory_order_release);return false;}
 return true;
}
void AudioEngine::Ring::serviceClear() noexcept {
 const uint32_t generation=gen.load(std::memory_order_acquire);
 if(generation!=ack.load(std::memory_order_relaxed)){
  r.store(w.load(std::memory_order_acquire),std::memory_order_release);
  ack.store(generation,std::memory_order_release);
 }
}
void AudioEngine::Ring::read(float* destination,uint32_t frames) noexcept {
 serviceClear();
 const uint32_t read=r.load(std::memory_order_relaxed),write=w.load(std::memory_order_acquire);
 const uint32_t take=std::min(frames,write-read),offset=(read&MASK)*2,count=take*2;
 const uint32_t first=std::min(count,CAP*2-offset);
 std::copy_n(data.data()+offset,first,destination);
 if(first<count)std::copy_n(data.data(),count-first,destination+first);
 if(take<frames){std::fill(destination+count,destination+frames*2,0.0f);under.fetch_add(frames-take,std::memory_order_relaxed);}
 r.store(read+take,std::memory_order_release);
}
AudioEngine::~AudioEngine(){stop();}
void AudioEngine::pullThunk(void* context,float* output,int32_t frames) noexcept {
 if(context)static_cast<AudioEngine*>(context)->render(output,frames);
}
bool AudioEngine::start(int32_t requestedRate,int32_t deviceId){
 std::lock_guard<std::mutex> lock(outputMutex_);
 if(output_ && output_->isRunning())return true;
 if(output_){output_->close();output_.reset();}
 sumSqMicro_.store(0,std::memory_order_relaxed);samples_.store(0,std::memory_order_relaxed);
 peak_.store(0,std::memory_order_relaxed);outputFrames_.store(0,std::memory_order_relaxed);limiter_.reset();
 paused_.store(true,std::memory_order_release);
 output_.reset(new(std::nothrow) sonicmix::audio::OboeAudioOutput());
 if(!output_)return false;
 if(!output_->open(requestedRate,deviceId,&AudioEngine::pullThunk,this)){
  output_->close();output_.reset();sampleRate_.store(0,std::memory_order_release);return false;
 }
 const int32_t actualRate=output_->actualFormat().sampleRate;
 if(actualRate<=0){
  output_->close();output_.reset();sampleRate_.store(0,std::memory_order_release);return false;
 }
 mixer_.setSampleRate(actualRate);
 limiter_.setSampleRate(actualRate);virtualBass_.setSampleRate(actualRate);
 if(!output_->start()){
  output_->close();output_.reset();sampleRate_.store(0,std::memory_order_release);return false;
 }
 output_->setBluetoothOutput(bluetoothOutput_.load(std::memory_order_acquire));
 sampleRate_.store(actualRate,std::memory_order_release);
 return true;
}
bool AudioEngine::startAAudio(int32_t requestedRate,int32_t deviceId){
 std::lock_guard<std::mutex> lock(outputMutex_);
 if(output_ && output_->isRunning())return true;
 if(output_){output_->close();output_.reset();}
 sumSqMicro_.store(0,std::memory_order_relaxed);samples_.store(0,std::memory_order_relaxed);
 peak_.store(0,std::memory_order_relaxed);outputFrames_.store(0,std::memory_order_relaxed);limiter_.reset();
 paused_.store(true,std::memory_order_release);
 output_.reset(new(std::nothrow) sonicmix::audio::AAudioOutput());
 if(!output_)return false;
 if(!output_->open(requestedRate,deviceId,&AudioEngine::pullThunk,this)){
  output_->close();output_.reset();sampleRate_.store(0,std::memory_order_release);return false;
 }
 const int32_t actualRate=output_->actualFormat().sampleRate;
 if(actualRate<=0){
  output_->close();output_.reset();sampleRate_.store(0,std::memory_order_release);return false;
 }
 mixer_.setSampleRate(actualRate);
 limiter_.setSampleRate(actualRate);virtualBass_.setSampleRate(actualRate);
 if(!output_->start()){
  output_->close();output_.reset();sampleRate_.store(0,std::memory_order_release);return false;
 }
 output_->setBluetoothOutput(bluetoothOutput_.load(std::memory_order_acquire));
 sampleRate_.store(actualRate,std::memory_order_release);
 return true;
}
bool AudioEngine::startAudioTrack(int32_t rate){
 if(rate<=0)return false;stop();
 sumSqMicro_.store(0,std::memory_order_relaxed);samples_.store(0,std::memory_order_relaxed);
 peak_.store(0,std::memory_order_relaxed);outputFrames_.store(0,std::memory_order_relaxed);limiter_.reset();
 sampleRate_.store(rate,std::memory_order_release);mixer_.setSampleRate(rate);limiter_.setSampleRate(rate);virtualBass_.setSampleRate(rate);paused_.store(true,std::memory_order_release);return true;
}
void AudioEngine::stop(){
 std::lock_guard<std::mutex> lock(outputMutex_);
 paused_.store(true,std::memory_order_release);sampleRate_.store(0,std::memory_order_release);
 if(output_){output_->stop();output_->close();output_.reset();}
}
bool AudioEngine::push(int deck,const float* pcm,uint32_t frames) noexcept{
 if(deck<0||deck>1||!pcm||!frames)return false;
 const int32_t configuredRate=sampleRate();
 const uint32_t rate=static_cast<uint32_t>(configuredRate>0?configuredRate:48'000);
 if(rate>0){
  const uint32_t limit=std::min<uint32_t>(CAP,rate*7u/10u);
  const uint32_t available=std::min<uint32_t>(limit,decks_[deck].available());
  if(frames>limit-available)return false;
 }
 return decks_[deck].write(pcm,frames);
}
void AudioEngine::clearDeck(int deck) noexcept{if(deck>=0&&deck<2)decks_[deck].clear();}
int32_t AudioEngine::sampleRate() const noexcept{return sampleRate_.load(std::memory_order_acquire);}
bool AudioEngine::isStarted() const noexcept {
 std::lock_guard<std::mutex> lock(outputMutex_);
 return output_ ? output_->isRunning() : sampleRate()>0;
}
bool AudioEngine::hasOutputError() const noexcept {
 std::lock_guard<std::mutex> lock(outputMutex_);
 return output_ && output_->hasError();
}
int32_t AudioEngine::latencyFrames() const noexcept{
 std::lock_guard<std::mutex> lock(outputMutex_);
 return output_?output_->latencyFrames():0;
}
void AudioEngine::setBluetoothOutput(bool enabled) noexcept {
 bluetoothOutput_.store(enabled,std::memory_order_release);
 std::lock_guard<std::mutex> lock(outputMutex_);
 if(output_)output_->setBluetoothOutput(enabled);
}
int32_t AudioEngine::outputDeviceId() const noexcept {
 std::lock_guard<std::mutex> lock(outputMutex_);
 return output_?output_->deviceId():-1;
}
void AudioEngine::render(float* output,int32_t frames) noexcept {
 if(!output||frames<=0)return;
 const uint32_t count=std::min<uint32_t>(static_cast<uint32_t>(frames),MAX_CB);
 if(paused_.load(std::memory_order_acquire)){
  decks_[0].serviceClear();decks_[1].serviceClear();
  std::fill_n(output,static_cast<size_t>(frames)*2,0.0f);return;
 }
 const uint64_t callbackFrameStart=outputFrames_.load(std::memory_order_relaxed);
 int handoffFrom=-1,handoffTo=-1;
 if(mixer_.isCrossfading()){
  const int outgoing=mixer_.outgoingDeck();
  const int incoming=1-outgoing;
  if(outgoing==0)decks_[0].read(a_.data(),count);else decks_[1].read(b_.data(),count);
  const uint64_t transitionStart=mixer_.isScheduledTransition()?mixer_.transitionStartFrame():callbackFrameStart;
  const uint32_t incomingOffset=static_cast<uint32_t>(std::min<uint64_t>(count,transitionStart>callbackFrameStart?transitionStart-callbackFrameStart:0));
  if(incomingOffset<count){
   if(incoming==0)decks_[0].read(a_.data()+incomingOffset*2,count-incomingOffset);
   else decks_[1].read(b_.data()+incomingOffset*2,count-incomingOffset);
  }
  if(incomingOffset>0){
   if(incoming==0)std::fill_n(a_.data(),incomingOffset*2,0.0f);
   else std::fill_n(b_.data(),incomingOffset*2,0.0f);
  }
  if(outgoing==0)std::fill_n(b_.data(),incomingOffset*2,0.0f);else std::fill_n(a_.data(),incomingOffset*2,0.0f);
 } else {
  const int active=mixer_.activeDeck(),next=1-active;
  float* current=active==0?a_.data():b_.data();
  float* other=active==0?b_.data():a_.data();
  decks_[next].serviceClear();
  int armed=next;
  const bool ended=decks_[active].ended.load(std::memory_order_acquire);
  decks_[active].serviceClear();
  const uint32_t left=decks_[active].available();
  if(ended&&left<count&&decks_[next].available()>0&&chain_.compare_exchange_strong(armed,-1,std::memory_order_acq_rel)){
   // 上一首的最后一个采样之后，同一个回调块里直接接下一首。
   decks_[active].read(current,left);
   decks_[next].read(current+left*2,count-left);
   chainFrame_.store(static_cast<int64_t>(callbackFrameStart+left),std::memory_order_release);
   handoffFrom=active;handoffTo=next;
  } else decks_[active].read(current,count);
  std::fill_n(other,count*2,0.0f);
 }
 mixer_.process(a_.data(),b_.data(),mix_.data(),count,callbackFrameStart);
 if(handoffTo>=0)mixer_.handoff(handoffFrom,handoffTo);
 virtualBass_.process(mix_.data(),count);
 limiter_.process(mix_.data(),count*2);
 // Copy and collect lightweight peak/RMS telemetry in one pass. This avoids a second
 // full read of the callback buffer and keeps the real-time path single precision.
 float sumSquares=0.0f,peak=0.0f;
 const uint32_t samples=count*2;
 for(uint32_t i=0;i<samples;i++){
  const float v=mix_[i];
  output[i]=v;
  sumSquares+=v*v;
  peak=std::max(peak,std::fabs(v));
 }
 if(frames>static_cast<int32_t>(count))std::fill(output+samples,output+frames*2,0.0f);
 sumSqMicro_.fetch_add(static_cast<uint64_t>(static_cast<double>(sumSquares)*1000000.0),std::memory_order_relaxed);
 samples_.fetch_add(count*2,std::memory_order_relaxed);
 float previous=peak_.load(std::memory_order_relaxed);
 while(peak>previous&&!peak_.compare_exchange_weak(previous,peak,std::memory_order_relaxed)){}
 outputFrames_.fetch_add(static_cast<uint64_t>(frames),std::memory_order_relaxed);
}
uint32_t AudioEngine::bufferedFrames(int deck) const noexcept{return deck>=0&&deck<2?decks_[deck].available():0;}
void AudioEngine::metrics(float* out) noexcept{
 if(!out)return;
 std::lock_guard<std::mutex> lock(outputMutex_);const uint64_t n=samples_.load(std::memory_order_relaxed);
 out[0]=n?static_cast<float>(std::sqrt((static_cast<double>(sumSqMicro_.load(std::memory_order_relaxed))/1000000.0)/n)):0.0f;
 out[1]=peak_.load(std::memory_order_relaxed);
 const auto f=output_?output_->actualFormat():sonicmix::audio::AudioOutputFormat{};
 out[2]=static_cast<float>(f.sampleRate>0?f.sampleRate:sampleRate());
 out[3]=static_cast<float>(f.framesPerBurst);out[4]=static_cast<float>(f.bufferSizeFrames);
 out[5]=limiter_.maxAttenuationDb();
}
void AudioEngine::counters(int64_t* out) noexcept{
 if(!out)return;
 std::lock_guard<std::mutex> lock(outputMutex_);out[0]=static_cast<int64_t>(decks_[0].under.load(std::memory_order_relaxed));
 out[1]=static_cast<int64_t>(decks_[1].under.load(std::memory_order_relaxed));
 out[2]=static_cast<int64_t>(limiter_.triggers());out[3]=output_?output_->underrunCount():-1;
}
}