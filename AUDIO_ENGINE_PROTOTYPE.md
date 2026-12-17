# SonicMix 音频引擎说明

当前版本的生产播放链路统一使用新的 PCM 音频引擎。旧版 `AudioEngine.cpp`、`AudioBridge.cpp`、`AudioEngine.h` 和 `NativeAudio.kt` 已从当前源码及 CMake 构建目标中移除。解码后的 PCM 由 `PlaybackAudioRouter` 路由至新的原生混音器和输出后端。

## 音频处理流程

`MediaCodecDeck` → 每个 Deck 独立的无锁 SPSC PCM 环形缓冲区 → `PrototypeMixer` → `PrototypeGainLimiter` → 当前输出后端。

- 每个解码协程是对应 Deck 环形缓冲区唯一的生产者。
- Oboe 和 AAudio 的原生输出回调负责消费数据；AudioTrack 由独立的高优先级线程拉取 PCM。
- 环形缓冲区清理由 generation / acknowledgement 握手机制完成，防止过期解码任务把旧数据重新写入已清空的缓冲区。
- 混音器组合 Deck 音量、自动响度归一化、输出路由增益、主音量和全局增益。两路音频同时播放时使用等功率交叉淡化。
- 立体声联动的前瞻限幅器使用预分配缓冲区，并支持 ceiling、knee、attack 和 release 参数；处理路径不分配内存、不加锁。
- 解码 PCM 转换为立体声 Float，支持单声道折叠和多声道下混。带状态的窗函数 Sinc 重采样器将数据转换到当前输出采样率。

## 输出后端

- **Oboe：** 默认后端，只通过 Maven Prefab 依赖接入。
- **AAudio：** 使用 Android NDK 系统 API，并链接系统提供的 `aaudio` 库。
- **AudioTrack：** 通过独立的高优先级线程，从同一个原生渲染器拉取立体声 Float PCM。
- 如果选择的 AAudio 或 AudioTrack 无法启动，路由器会尝试使用 Oboe；当前没有旧引擎回退路径。
- 输出设备在打开后端时应用。路由器会在系统支持的情况下报告实际后端、采样率、输出设备、缓冲区、延迟和 underrun 信息。

## 输出恢复与生命周期

`PlaybackAudioRouter` 统一管理输出生命周期和故障恢复。运行在 `Dispatchers.IO` 上的协程会监控启动失败或断开的输出，并按 200 毫秒至 2 秒的指数退避间隔重试。

连续失败五次后，播放器会提示 `音频输出不可用 · 点击重试`，后台仍会继续尝试恢复。重新打开成功后会重置失败计数。恢复过程中会保留原本的暂停 / 播放意图。

Oboe 和 AAudio 的实时回调以及共享原生渲染器必须始终避免 JNI 调用、加锁、日志输出和堆内存分配。AudioTrack 工作线程不属于上述原生实时回调，通过直接缓冲区 JNI 桥接拉取 PCM。

## CI 与真机验证

GitHub Actions 会运行 `scripts/verify_audio_recovery.py`，并执行完整构建：

```bash
./gradlew --no-daemon --stacktrace assembleDebug assembleRelease bundleRelease
```

CI 检查源码约束并生成 Debug APK、Release APK 和 AAB，但不能代替真机音频测试。建议在扬声器、有线耳机和蓝牙设备上验证：

1. 44.1 kHz、48 kHz、96 kHz 及 192 kHz 以上 FLAC 的音高、速度和稳定性。
2. 蓝牙与有线设备的路由、重连恢复、underrun，以及与其他播放器的音量一致性。
3. 拖动进度、暂停 / 恢复、暂停时切歌、单曲循环和 AutoMix 过渡，确认没有爆音或旧 Deck 残留音频。
4. Oboe、AAudio 和 AudioTrack 之间切换，并核对系统实际协商的采样率和输出设备。
5. 音频焦点丢失、duck、恢复、后台播放，以及暂停或播放期间输出设备断开。
6. 高峰值音频下的限幅表现，以及安静和响亮曲目之间的自动响度归一化效果。

**CI 通过不等于设备级音频行为已经全部验证。** 真机测试结果应与自动化构建结果分开记录。
