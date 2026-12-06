#include "OboeAudioOutput.h"

#include <algorithm>

namespace sonicmix::audio {

OboeAudioOutput::~OboeAudioOutput() {
    close();
}

bool OboeAudioOutput::open(int32_t requestedSampleRate,
                           PullPcmCallback pull,
                           void* context) noexcept {
    close();
    if (pull == nullptr) return false;

    oboe::AudioStreamBuilder builder;
    builder.setDirection(oboe::Direction::Output)
        ->setPerformanceMode(oboe::PerformanceMode::LowLatency)
        ->setSharingMode(oboe::SharingMode::Shared)
        ->setFormat(oboe::AudioFormat::Float)
        ->setChannelCount(oboe::ChannelCount::Stereo)
        ->setDataCallback(this);

    if (requestedSampleRate > 0) {
        builder.setSampleRate(requestedSampleRate);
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
    // Timestamp-derived latency is intentionally left unavailable until measured
    // off the real-time callback thread. Zero means "not reported".
    return 0;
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
