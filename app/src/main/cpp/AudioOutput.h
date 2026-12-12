#pragma once

#include <cstdint>

namespace sonicmix::audio {

struct AudioOutputFormat final {
    int32_t sampleRate = 0;
    int32_t channelCount = 2;
    int32_t framesPerBurst = 0;
    int32_t bufferCapacityFrames = 0;
    int32_t bufferSizeFrames = 0;
    int32_t bitsPerSample = 32;
    bool floatingPoint = true;
};

/**
 * Pull contract shared by every output backend.
 *
 * The backend owns its output thread and asks the mixer for exactly the number
 * of frames it can consume. The callback must be real-time safe: no locks,
 * allocations, logging, JNI, or blocking operations. The mixer owns all
 * buffering, deck selection, crossfade, gain and limiting before PCM reaches
 * an output backend.
 */
using PullPcmCallback = void (*)(void* context, float* output,
                                 int32_t frameCount) noexcept;

/** Backend contract. Implementations must not process or alter PCM gain. */
class AudioOutput {
public:
    virtual ~AudioOutput() = default;

    virtual bool open(int32_t requestedSampleRate, int32_t requestedDeviceId,
                      PullPcmCallback pull,
                      void* context) noexcept = 0;
    virtual bool start() noexcept = 0;
    virtual bool isRunning() const noexcept = 0;
    virtual bool hasError() const noexcept = 0;
    virtual void pause() noexcept = 0;
    virtual void stop() noexcept = 0;
    virtual void close() noexcept = 0;

    virtual int32_t latencyFrames() const noexcept = 0;
    virtual int32_t deviceId() const noexcept = 0;
    virtual void setBluetoothOutput(bool enabled) noexcept = 0;
    virtual int32_t underrunCount() const noexcept = 0;
    virtual AudioOutputFormat actualFormat() const noexcept = 0;
};

} // namespace sonicmix::audio
