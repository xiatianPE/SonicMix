#pragma once
#include <atomic>
#include <cstdint>
namespace sonicmix::prototype {
/**
 * Virtual bass (missing-fundamental psychoacoustics) for small speakers.
 *
 * Chain (stereo interleaved float, in place):
 *   mono bass band (LP cutoff, HP 25 Hz) -> asymmetric tanh waveshaper (generates 2nd/3rd/... harmonics)
 *   -> DC blocker -> band-pass (lowCut*1.5 .. cutoff*3) -> * amount -> added to both channels.
 *   Optionally the original signal is high-passed at lowCut so the speaker is not driven below its limit.
 *
 * Real-time safe: no allocation, no locks, no logging. Parameters are lock-free atomics.
 * Enabling / disabling is cross-faded (~30 ms) to avoid clicks.
 */
class VirtualBass final {
public:
 void process(float* interleavedStereo,uint32_t frames) noexcept;
 void setSampleRate(int32_t rate) noexcept {sampleRate_.store(rate,std::memory_order_relaxed);resetRequested_.store(true,std::memory_order_release);}
 void setParams(bool enabled,float amount,float cutoffHz,float lowCutHz) noexcept;
 void reset() noexcept {resetRequested_.store(true,std::memory_order_release);}
private:
 struct Biquad {
  double b0=1,b1=0,b2=0,a1=0,a2=0,z1=0,z2=0;
  void lowpass(double fs,double fc,double q) noexcept;
  void highpass(double fs,double fc,double q) noexcept;
  void clear() noexcept {z1=z2=0;}
  inline double run(double x) noexcept {const double y=b0*x+z1;z1=b1*x-a1*y+z2;z2=b2*x-a2*y;return y;}
 };
 void configure(int32_t rate,float cutoffHz,float lowCutHz) noexcept;
 void clearState() noexcept;
 std::atomic<bool> enabled_{false},resetRequested_{true};
 std::atomic<float> amount_{0.5f},cutoffHz_{120.f},lowCutHz_{50.f};
 std::atomic<int32_t> sampleRate_{48000};
 int32_t activeRate_=0;float activeCutoff_=0.f,activeLowCut_=0.f;
 // Extraction: 4th-order LP (2 cascaded) + subsonic HP
 Biquad extractLp_[2],extractHp_;
 // Harmonic shaping: DC blocker, band-pass HP (2nd order) and LP (2nd order)
 Biquad dcBlock_,harmHp_,harmLp_;
 // Speaker protection HP on the original signal, per channel
 Biquad protectHp_[2][2];
 float wet_=0.f,amountSmooth_=0.f,smoothCoef_=0.f;
};
}
