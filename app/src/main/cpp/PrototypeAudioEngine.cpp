#include "PrototypeAudioEngine.h"
#include <algorithm>
#include <cmath>
namespace sonicmix::prototype {
bool AudioEngine::Ring::write(const float*s,uint32_t n) noexcept{
 if(!s||!n||n>CAP)return false;uint32_t g=gen.load(std::memory_order_acquire);if(g!=ack.load(std::memory_order_acquire))return false;
 uint32_t w0=w.load(std::memory_order_relaxed),r0=r.load(std::memory_order_acquire);if(n>CAP-(w0-r0))return false;
 uint32_t at=(w0&MASK)*2,c=n*2,first=std::min(c,CAP*2-at);std::copy_n(s,first,data.data()+at);if(first<c)std::copy_n(s+first,c-first,data.data());
 if(gen.load(std::memory_order_acquire)!=g)return false;w.store(w0+n,std::memory_order_release);if(gen.load(std::memory_order_acquire)!=g){generation.fetch_add(1,std::memory_order_release);return false;}return true;
}
void AudioEngine::Ring::serviceClear() noexcept{uint32_t g=gen.load(std::memory_order_acquire);if(g!=ack.load(std::memory_order_relaxed)){r.store(w.load(std::memory_order_acquire),std::memory_order_release);ack.store(g,std::memory_order_release);}}
void AudioEngine::Ring::read(float*d,uint32_t n) noexcept{
 serviceClear();
 uint32_t r0=r.load(std::memory_order_relaxed),w0=w.load(std::memory_order_acquire),take=std::min(n,w0-r0),at=(r0&MASK)*2,c=take*2,first=std::min(c,CAP*2-at);
 std::copy_n(data.data()+at,first,d);if(first<c)std::copy_n(data.data(),c-first,d+first);
 if(take<n){std::fill(d+c,d+n*2,0.f);under.fetch_add(n-take,std::memory_order_relaxed);}r.store(r0+take,std::memory_order_release);
}
AudioEngine::~AudioEngine(){stop();}
bool AudioEngine::start(){if(stream_)return true;oboe::AudioStreamBuilder b;b.setDirection(oboe::Direction::Output)->setPerformanceMode(oboe::PerformanceMode::LowLatency)->setSharingMode(oboe::SharingMode::Shared)->setFormat(oboe::AudioFormat::Float)->setChannelCount(oboe::ChannelCount::Stereo)->setDataCallback(this);
 if(b.openStream(stream_)!=oboe::Result::OK||!stream_)return false;sumSqMicro_.store(0,std::memory_order_relaxed);samples_.store(0,std::memory_order_relaxed);peak_.store(0,std::memory_order_relaxed);limiter_.reset();int burst=stream_->getFramesPerBurst(),cap=stream_->getBufferCapacityInFrames();if(burst>0&&cap>0)stream_->setBufferSizeInFrames(std::min(burst*4,cap));auto started=stream_->requestStart();if(started!=oboe::Result::OK){stream_->close();stream_.reset();return false;}return true;}
void AudioEngine::stop(){if(stream_){stream_->requestStop();stream_->close();stream_.reset();}}
bool AudioEngine::push(int d,const float*p,uint32_t n)noexcept{return d>=0&&d<2&&decks_[d].write(p,n);}
void AudioEngine::clearDeck(int d)noexcept{if(d>=0&&d<2)decks_[d].clear();}
int32_t AudioEngine::sampleRate()const noexcept{return stream_?stream_->getSampleRate():0;}
oboe::DataCallbackResult AudioEngine::onAudioReady(oboe::AudioStream*,void*data,int32_t frames){
 auto*out=static_cast<float*>(data);if(frames<=0)return oboe::DataCallbackResult::Continue;uint32_t n=std::min<uint32_t>(frames,MAX_CB);
 if(mixer_.isCrossfading()){decks_[0].read(a_.data(),n);decks_[1].read(b_.data(),n);}
 else if(mixer_.activeDeck()==0){decks_[0].read(a_.data(),n);decks_[1].serviceClear();std::fill_n(b_.data(),n*2,0.f);}
 else{decks_[1].read(b_.data(),n);decks_[0].serviceClear();std::fill_n(a_.data(),n*2,0.f);}
 mixer_.process(a_.data(),b_.data(),mix_.data(),n);limiter_.process(mix_.data(),n*2);std::copy_n(mix_.data(),n*2,out);
 if(frames>int32_t(n))std::fill(out+n*2,out+frames*2,0.f);double ss=0;float pk=0;for(uint32_t i=0;i<n*2;i++){float v=out[i];ss+=double(v)*v;pk=std::max(pk,std::fabs(v));}
 sumSqMicro_.fetch_add(static_cast<uint64_t>(ss*1000000.0),std::memory_order_relaxed);samples_.fetch_add(n*2,std::memory_order_relaxed);float old=peak_.load(std::memory_order_relaxed);while(pk>old&&!peak_.compare_exchange_weak(old,pk,std::memory_order_relaxed)){}return oboe::DataCallbackResult::Continue;}
uint32_t AudioEngine::bufferedFrames(int d)const noexcept{return d>=0&&d<2?decks_[d].available():0;}
void AudioEngine::metrics(float*out)noexcept{if(!out)return;uint64_t n=samples_.load(std::memory_order_relaxed);out[0]=n?float(std::sqrt((double(sumSqMicro_.load(std::memory_order_relaxed))/1000000.0)/n)):0;out[1]=peak_.load(std::memory_order_relaxed);out[2]=float(sampleRate());out[3]=stream_?float(stream_->getFramesPerBurst()):0;out[4]=stream_?float(stream_->getBufferSizeInFrames()):0;out[5]=limiter_.maxAttenuationDb();}
void AudioEngine::counters(int64_t*out)noexcept{if(!out)return;out[0]=decks_[0].under.load(std::memory_order_relaxed);out[1]=decks_[1].under.load(std::memory_order_relaxed);out[2]=limiter_.triggers();out[3]=-1;if(stream_){auto x=stream_->getXRunCount();out[3]=x?x.value():-1;}}
}