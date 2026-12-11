#pragma once

#include "AudioOutput.h"
#include <aaudio/AAudio.h>
#include <atomic>

namespace sonicmix::audio {

class AAudioOutput final : public AudioOutput {
public:
    ~AAudioOutput() override;

    bool open(int32_t requestedSampleRate, int32_t requestedDeviceId, PullPcmCallback pull,
              void* context) noexcept override;
    bool start() noexcept override;
    bool isRunning() const noexcept override;
    void pause() noexcept override;
    void stop() noexcept override;
    void close() noexcept override;

    bool hasError() const noexcept override;
    int32_t latencyFrames() const noexcept override;
    int32_t deviceId() const noexcept override;
    void setBluetoothOutput(bool enabled) noexcept override;
    int32_t underrunCount() const noexcept override;
    AudioOutputFormat actualFormat() const noexcept override;

private:
    static aaudio_data_callback_result_t onAudioReady(
        AAudioStream* stream, void* userData, void* audioData,
        int32_t numFrames) noexcept;
    static void onErrorAfterClose(AAudioStream* stream, void* userData,
                                  aaudio_result_t error) noexcept;

    AAudioStream* stream_ = nullptr;
    PullPcmCallback pull_ = nullptr;
    void* context_ = nullptr;
    std::atomic<int32_t> errorCode_{0};
};

} // namespace sonicmix::audio
