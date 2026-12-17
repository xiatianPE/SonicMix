#pragma once

#include "AudioOutput.h"
#include <oboe/Oboe.h>
#include <atomic>
#include <memory>

namespace sonicmix::audio {

class OboeAudioOutput final : public AudioOutput,
                              public oboe::AudioStreamDataCallback,
                              public oboe::AudioStreamErrorCallback {
public:
    ~OboeAudioOutput() override;

    bool open(int32_t requestedSampleRate, int32_t requestedDeviceId, PullPcmCallback pull,
              void* context) noexcept override;
    bool start() noexcept override;
    bool isRunning() const noexcept override;
    bool hasError() const noexcept override;
    void pause() noexcept override;
    void stop() noexcept override;
    void close() noexcept override;

    int32_t latencyFrames() const noexcept override;
    int32_t deviceId() const noexcept override;
    void setBluetoothOutput(bool enabled) noexcept override;
    int32_t underrunCount() const noexcept override;
    AudioOutputFormat actualFormat() const noexcept override;

    void onErrorBeforeClose(oboe::AudioStream* stream, oboe::Result error) override;
    void onErrorAfterClose(oboe::AudioStream* stream, oboe::Result error) override;

    oboe::DataCallbackResult onAudioReady(
        oboe::AudioStream* stream, void* audioData,
        int32_t numFrames) override;

private:
    std::shared_ptr<oboe::AudioStream> stream_;
    PullPcmCallback pull_ = nullptr;
    void* context_ = nullptr;
    std::atomic<int32_t> errorCode_{0};
};

} // namespace sonicmix::audio
