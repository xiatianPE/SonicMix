#include "AAudioOutput.h"

#include <algorithm>
#include <climits>
#include <time.h>

namespace sonicmix::audio {

AAudioOutput::~AAudioOutput() {
    close();
}

bool AAudioOutput::open(int32_t requestedSampleRate, int32_t requestedDeviceId,
                        PullPcmCallback pull,
                        void* context) noexcept {
    close();
    errorCode_.store(0, std::memory_order_release);
    if (pull == nullptr) return false;

    AAudioStreamBuilder* builder = nullptr;
    if (AAudio_createStreamBuilder(&builder) != AAUDIO_OK || builder == nullptr) {
        return false;
    }

    AAudioStreamBuilder_setDirection(builder, AAUDIO_DIRECTION_OUTPUT);
    AAudioStreamBuilder_setSharingMode(builder, AAUDIO_SHARING_MODE_SHARED);
    AAudioStreamBuilder_setPerformanceMode(builder, AAUDIO_PERFORMANCE_MODE_LOW_LATENCY);
    AAudioStreamBuilder_setFormat(builder, AAUDIO_FORMAT_PCM_FLOAT);
    AAudioStreamBuilder_setChannelCount(builder, 2);
    AAudioStreamBuilder_setUsage(builder, AAUDIO_USAGE_MEDIA);
    AAudioStreamBuilder_setContentType(builder, AAUDIO_CONTENT_TYPE_MUSIC);
    if (requestedSampleRate > 0) {
        AAudioStreamBuilder_setSampleRate(builder, requestedSampleRate);
    }
    if (requestedDeviceId >= 0) {
        AAudioStreamBuilder_setDeviceId(builder, requestedDeviceId);
    }
    AAudioStreamBuilder_setDataCallback(builder, &AAudioOutput::onAudioReady, this);
    AAudioStreamBuilder_setErrorCallback(builder, &AAudioOutput::onErrorAfterClose, this);

    const aaudio_result_t result = AAudioStreamBuilder_openStream(builder, &stream_);
    AAudioStreamBuilder_delete(builder);
    if (result != AAUDIO_OK || stream_ == nullptr) {
        if (stream_ != nullptr) AAudioStream_close(stream_);
        stream_ = nullptr;
        return false;
    }

    pull_ = pull;
    context_ = context;

    const int32_t burst = AAudioStream_getFramesPerBurst(stream_);
    const int32_t capacity = AAudioStream_getBufferCapacityInFrames(stream_);
    if (burst > 0 && capacity > 0) {
        const int32_t target = std::min(burst * 4, capacity);
        // Best effort, like the Oboe backend: some devices refuse to resize the buffer
        // but the stream is still perfectly usable. Failing here made the AAudio mode
        // silently fall back to Oboe.
        (void)AAudioStream_setBufferSizeInFrames(stream_, target);
    }
    return true;
}

bool AAudioOutput::start() noexcept {
    return stream_ != nullptr &&
           AAudioStream_requestStart(stream_) == AAUDIO_OK;
}

bool AAudioOutput::isRunning() const noexcept {
    if (stream_ == nullptr || hasError()) return false;
    const aaudio_stream_state_t state = AAudioStream_getState(stream_);
    return state == AAUDIO_STREAM_STATE_STARTING ||
           state == AAUDIO_STREAM_STATE_STARTED;
}

bool AAudioOutput::hasError() const noexcept {
    return errorCode_.load(std::memory_order_acquire) != 0;
}

void AAudioOutput::pause() noexcept {
    if (stream_ != nullptr) AAudioStream_requestPause(stream_);
}

void AAudioOutput::stop() noexcept {
    if (stream_ != nullptr) AAudioStream_requestStop(stream_);
}

void AAudioOutput::close() noexcept {
    AAudioStream* stream = stream_;
    stream_ = nullptr;
    if (stream != nullptr) {
        AAudioStream_requestStop(stream);
        AAudioStream_close(stream);
    }
    pull_ = nullptr;
    context_ = nullptr;
}

int32_t AAudioOutput::latencyFrames() const noexcept {
    if (stream_ == nullptr) return 0;
    int64_t framePosition = 0;
    int64_t timeNanoseconds = 0;
    const aaudio_result_t timestampResult = AAudioStream_getTimestamp(
        stream_, CLOCK_MONOTONIC, &framePosition, &timeNanoseconds);
    if (timestampResult != AAUDIO_OK) return 0;

    const int64_t framesWritten = AAudioStream_getFramesWritten(stream_);
    if (framesWritten < 0 || framePosition < 0) return 0;
    const int64_t queuedFrames = std::max<int64_t>(0, framesWritten - framePosition);
    return static_cast<int32_t>(std::min<int64_t>(
        queuedFrames, static_cast<int64_t>(INT_MAX)));
}

int32_t AAudioOutput::deviceId() const noexcept {
    return stream_ != nullptr ? AAudioStream_getDeviceId(stream_) : -1;
}

void AAudioOutput::setBluetoothOutput(bool enabled) noexcept {
    if (stream_ == nullptr) return;
    const int32_t burst = AAudioStream_getFramesPerBurst(stream_);
    const int32_t capacity = AAudioStream_getBufferCapacityInFrames(stream_);
    if (burst <= 0 || capacity <= 0) return;
    const int32_t bursts = enabled ? 16 : 4;
    (void)AAudioStream_setBufferSizeInFrames(stream_, std::min(burst * bursts, capacity));
}

int32_t AAudioOutput::underrunCount() const noexcept {
    return stream_ != nullptr ? AAudioStream_getXRunCount(stream_) : -1;
}

AudioOutputFormat AAudioOutput::actualFormat() const noexcept {
    AudioOutputFormat result;
    if (stream_ == nullptr) return result;
    result.sampleRate = AAudioStream_getSampleRate(stream_);
    result.channelCount = AAudioStream_getChannelCount(stream_);
    result.framesPerBurst = AAudioStream_getFramesPerBurst(stream_);
    result.bufferCapacityFrames = AAudioStream_getBufferCapacityInFrames(stream_);
    result.bufferSizeFrames = AAudioStream_getBufferSizeInFrames(stream_);
    result.bitsPerSample = 32;
    result.floatingPoint = AAudioStream_getFormat(stream_) == AAUDIO_FORMAT_PCM_FLOAT;
    return result;
}

aaudio_data_callback_result_t AAudioOutput::onAudioReady(
    AAudioStream*, void* userData, void* audioData, int32_t numFrames) noexcept {
    if (numFrames <= 0) return AAUDIO_CALLBACK_RESULT_CONTINUE;
    auto* self = static_cast<AAudioOutput*>(userData);
    auto* output = static_cast<float*>(audioData);
    if (self != nullptr && self->pull_ != nullptr) {
        self->pull_(self->context_, output, numFrames);
    } else if (output != nullptr) {
        std::fill_n(output, static_cast<size_t>(numFrames) * 2, 0.0f);
    }
    return AAUDIO_CALLBACK_RESULT_CONTINUE;
}

void AAudioOutput::onErrorAfterClose(
    AAudioStream*, void* userData, aaudio_result_t error) noexcept {
    // Publish only an atomic error; recovery runs on the controller IO thread.
    auto* self = static_cast<AAudioOutput*>(userData);
    if (self != nullptr) self->errorCode_.store(static_cast<int32_t>(error), std::memory_order_release);
}

} // namespace sonicmix::audio
