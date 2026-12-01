#include "AudioEngine.h"
#include <cmath>

namespace sonicmix {
bool AudioEngine::start() {
    if (stream_) return true;
    oboe::AudioStreamBuilder builder;
    builder.setDirection(oboe::Direction::Output)
        ->setPerformanceMode(oboe::PerformanceMode::LowLatency)
        ->setSharingMode(oboe::SharingMode::Shared)
        ->setFormat(oboe::AudioFormat::Float)
        ->setChannelCount(kChannels)
        ->setSampleRate(48000)
        ->setDataCallback(this);
    const auto result = builder.openStream(stream_);
    if (result != oboe::Result::OK || !stream_) return false;
    return stream_->requestStart() == oboe::Result::OK;
}

void AudioEngine::stop() {
    if (stream_) {
        stream_->requestStop();
        stream_->close();
        stream_.reset();
    }
    paused_.store(false);
}

bool AudioEngine::push(int deck, const float* pcm, uint32_t frames) {
    if (deck < 0 || deck > 1 || pcm == nullptr) return false;
    return decks_[deck].write(pcm, frames);
}

void AudioEngine::setGain(int deck, float gain) {
    if (deck < 0 || deck > 1) return;
    gains_[deck].store(std::clamp(gain, 0.0f, 1.0f),
                       std::memory_order_relaxed);
}

void AudioEngine::clearDeck(int deck) {
    if (deck >= 0 && deck <= 1) decks_[deck].reset();
}

oboe::DataCallbackResult AudioEngine::onAudioReady(
    oboe::AudioStream*, void* audioData, int32_t numFrames) {
    auto* out = static_cast<float*>(audioData);
    if (numFrames <= 0) return oboe::DataCallbackResult::Continue;
    if (paused_.load(std::memory_order_relaxed)) {
        std::fill(out, out + numFrames * 2, 0.0f);
        return oboe::DataCallbackResult::Continue;
    }

    constexpr int kMaxFrames = 2048;
    if (numFrames > kMaxFrames) {
        std::fill(out, out + numFrames * 2, 0.0f);
        return oboe::DataCallbackResult::Continue;
    }

    thread_local std::array<float, kMaxFrames * 2> a{};
    thread_local std::array<float, kMaxFrames * 2> b{};
    std::fill(a.begin(), a.begin() + numFrames * 2, 0.0f);
    std::fill(b.begin(), b.begin() + numFrames * 2, 0.0f);

    decks_[0].read(a.data(), static_cast<uint32_t>(numFrames));
    decks_[1].read(b.data(), static_cast<uint32_t>(numFrames));
    const float ga = gains_[0].load(std::memory_order_relaxed);
    const float gb = gains_[1].load(std::memory_order_relaxed);

    for (int i = 0; i < numFrames * 2; ++i) {
        const float mixed = a[i] * ga + b[i] * gb;
        // Temporary safety clamp. A look-ahead limiter is a later DSP stage.
        out[i] = std::clamp(mixed, -1.0f, 1.0f);
    }
    return oboe::DataCallbackResult::Continue;
}
}
