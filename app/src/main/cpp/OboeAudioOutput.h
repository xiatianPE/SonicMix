#pragma once

#include "AudioOutput.h"
#include <oboe/Oboe.h>
#include <memory>

namespace sonicmix::audio {

class OboeAudioOutput final : public AudioOutput,
                              public oboe::AudioStreamDataCallback {
public:
    ~OboeAudioOutput() override;

    bool open(int32_t requestedSampleRate, PullPcmCallback pull,
              void* context) noexcept override;
    bool start() noexcept override;
    bool isRunning() const noexcept override;
    void pause() noexcept override;
    void stop() noexcept override;
    void close() noexcept override;

    int32_t latencyFrames() const noexcept override;
    int32_t deviceId() const noexcept override;
    void setBluetoothOutput(bool enabled) noexcept override;
    int32_t underrunCount() const noexcept override;
    AudioOutputFormat actualFormat() const noexcept override;

    oboe::DataCallbackResult onAudioReady(
        oboe::AudioStream* stream, void* audioData,
        int32_t numFrames) override;

private:
    std::shared_ptr<oboe::AudioStream> stream_;
    PullPcmCallback pull_ = nullptr;
    void* context_ = nullptr;
};

} // namespace sonicmix::audio
