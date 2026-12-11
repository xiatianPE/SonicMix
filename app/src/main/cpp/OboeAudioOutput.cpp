#include "OboeAudioOutput.h"

#include <algorithm>
#include <cmath>

namespace sonicmix::audio {

OboeAudioOutput::~OboeAudioOutput() {
    close();
}

bool OboeAudioOutput::open(int32_t requestedSampleRate, int32_t requestedDeviceId,
                           PullPcmCallback pull,
                           void* context) noexcept {
    close();
    errorCode_.store(0, std::memory_order_release);
    if (pull == nullptr) return false;

    oboe::AudioStreamBuilder builder;
    builder.setDirection(oboe::Direction::Output)
        ->setPerformanceMode(oboe::PerformanceMode::LowLatency)
        ->setSharingMode(oboe::SharingMode::Shared)
        ->setFormat(oboe::AudioFormat::Float)
        ->setChannelCount(oboe::ChannelCount::Stereo)
        ->setDataCallback(this)
        ->setErrorCallback(this);

    if (requestedSampleRate > 0) {
        builder.setSampleRate(requestedSampleRate);
    }
    if (requestedDeviceId >= 0) {
        builder.setDeviceId(requestedDeviceId);
    }

    if (builder.openStream(stream_) != oboe::Result::OK || !stream_) {
        stream_.reset();
        return false;
    }

    pull_ = pull;
    context_ = context;

    const int32_t burst = stream_->getFramesPerBurst();
    const int32_t capacity = stream_->getBufferCapacityInFrames();
    if (burst > 0 && capacity > 0) {
        stream_->setBufferSizeInFrames(std::min(burst * 4, capacity));
    }
    return true;
}

bool OboeAudioOutput::start() noexcept {
    return stream_ && stream_->requestStart() == oboe::Result::OK;
}

bool OboeAudioOutput::isRunning() const noexcept {
    if (!stream_ || hasError()) return false;
    const auto state = stream_->getState();
    return state == oboe::StreamState::Starting || state == oboe::StreamState::Started;
}

bool OboeAudioOutput::hasError() const noexcept {
    return errorCode_.load(std::memory_order_acquire) != 0;
}

void OboeAudioOutput::onErrorBeforeClose(oboe::AudioStream*, oboe::Result error) {
    errorCode_.store(static_cast<int32_t>(error), std::memory_order_release);
}

void OboeAudioOutput::onErrorAfterClose(oboe::AudioStream*, oboe::Result error) {
    errorCode_.store(static_cast<int32_t>(error), std::memory_order_release);
}

void OboeAudioOutput::pause() noexcept {
    if (stream_) stream_->requestPause();
}

void OboeAudioOutput::stop() noexcept {
    if (stream_) stream_->requestStop();
}

void OboeAudioOutput::close() noexcept {
    if (stream_) {
        stream_->requestStop();
        stream_->close();
        stream_.reset();
    }
    pull_ = nullptr;
    context_ = nullptr;
}

int32_t OboeAudioOutput::latencyFrames() const noexcept {
    // Query only from the controller/settings thread, never from onAudioReady().
    if (!stream_) return 0;
    const auto latencyResult = stream_->calculateLatencyMillis();
    if (!latencyResult) return 0;
    const double latencyMillis = latencyResult.value();
    if (!std::isfinite(latencyMillis) || latencyMillis <= 0.0) return 0;

    const int32_t rate = stream_->getSampleRate();
    if (rate <= 0) return 0;
    return std::max<int32_t>(
        0, static_cast<int32_t>(latencyMillis * static_cast<double>(rate) / 1000.0));
}

int32_t OboeAudioOutput::deviceId() const noexcept {
    return stream_ ? stream_->getDeviceId() : -1;
}

void OboeAudioOutput::setBluetoothOutput(bool enabled) noexcept {
    if (!stream_) return;
    const int32_t burst = stream_->getFramesPerBurst();
    const int32_t capacity = stream_->getBufferCapacityInFrames();
    if (burst <= 0 || capacity <= 0) return;
    const int32_t bursts = enabled ? 16 : 4;
    (void)stream_->setBufferSizeInFrames(std::min(burst * bursts, capacity));
}

int32_t OboeAudioOutput::underrunCount() const noexcept {
    if (!stream_) return -1;
    const auto count = stream_->getXRunCount();
    return count ? count.value() : -1;
}

AudioOutputFormat OboeAudioOutput::actualFormat() const noexcept {
    AudioOutputFormat result;
    if (!stream_) return result;

    result.sampleRate = stream_->getSampleRate();
    result.channelCount = stream_->getChannelCount();
    result.framesPerBurst = stream_->getFramesPerBurst();
    result.bufferCapacityFrames = stream_->getBufferCapacityInFrames();
    result.bufferSizeFrames = stream_->getBufferSizeInFrames();
    result.bitsPerSample = 32;
    result.floatingPoint = stream_->getFormat() == oboe::AudioFormat::Float;
    return result;
}

oboe::DataCallbackResult OboeAudioOutput::onAudioReady(
    oboe::AudioStream*, void* audioData, int32_t numFrames) {
    if (numFrames <= 0) return oboe::DataCallbackResult::Continue;

    auto* output = static_cast<float*>(audioData);
    if (pull_ != nullptr) {
        pull_(context_, output, numFrames);
    } else {
        std::fill_n(output, static_cast<size_t>(numFrames) * 2, 0.0f);
    }
    return oboe::DataCallbackResult::Continue;
}

} // namespace sonicmix::audio
