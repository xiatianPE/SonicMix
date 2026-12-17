# SonicMix

<p align="center">
  <strong>面向本地音乐的 Android 播放器</strong><br>
  基于 Kotlin、Jetpack Compose、MediaCodec 与原生 PCM 音频引擎构建
</p>

SonicMix 是一个专注于本地曲库、流畅播放和无缝混音体验的 Android 音乐播放器。项目以本地音乐文件为核心，通过 MediaStore 管理曲库，使用双路 MediaCodec 解码，并由原生音频引擎完成混音与输出。

- **系统要求：** Android 10（API 29）及以上
- **界面：** Kotlin + Jetpack Compose
- **解码：** Android MediaCodec，双 Deck 解码
- **音频输出：** Oboe、AAudio、AudioTrack
- **音频处理：** PCM 混音、采样率转换、响度增益与前瞻限幅
- **许可证：** 项目自有代码采用 Apache License 2.0，第三方组件遵循各自许可证

## 功能与架构

### 本地曲库与播放

- 通过 MediaStore 扫描和管理设备中的本地音乐。
- 使用双路 MediaCodec 解码，为切歌和双曲混音提供基础。
- 支持内嵌标签读取、歌词解析和曲目信息管理。
- 播放队列、播放状态与会话恢复由独立组件管理。

### AutoMix 与音频处理

- 双 Deck PCM 音频链路，支持两首曲目同时参与混音。
- 根据曲目分析结果规划过渡，并使用等功率交叉淡化。
- 支持 PCM 16-bit、Float 和打包 24-bit 解码输出。
- 单声道转立体声、多声道下混，以及带状态的窗函数 Sinc 重采样。
- 立体声联动的前瞻限幅器，预分配处理缓冲区，避免实时音频路径分配和加锁。

### 液态玻璃界面与歌词

- 使用 Jetpack Compose 构建播放器和设置界面。
- 播放界面、动态封面和歌词动效采用独立 UI 组件。
- 支持内嵌歌词、逐字歌词及 TTML 歌词解析。
- 界面效果以清晰、克制和播放过程中的连贯性为目标。

## 音频链路

`MediaCodecDeck` → 每个 Deck 独立的无锁 SPSC PCM 环形缓冲区 → `PrototypeMixer` → `PrototypeGainLimiter` → 当前输出后端。

- 每个解码协程是对应环形缓冲区唯一的生产者。
- Oboe / AAudio 回调负责消费 PCM；AudioTrack 使用独立的高优先级拉取线程。
- 环形缓冲区通过 generation / acknowledgement 握手机制清理，避免旧解码数据重新写入。
- 原生实时回调及共享渲染路径不执行 JNI 调用、加锁、日志输出或堆内存分配。
- 输出路由由 `PlaybackAudioRouter` 统一管理；请求的 AAudio 或 AudioTrack 后端无法启动时，会尝试回退到 Oboe。

输出故障恢复监控由 Kotlin 协程运行在 `Dispatchers.IO`，不阻塞播放和界面线程。更多实现说明见 [音频引擎说明](AUDIO_ENGINE_PROTOTYPE.md)。

## 开发环境

| 工具 | 版本 |
| --- | --- |
| JDK | 17 |
| Android SDK Platform | 35 |
| Android Build Tools | 35.0.0 |
| Android NDK | 27.2.12479018 |
| CMake | 3.22.1 |
| Gradle Wrapper | 8.9 |

### Oboe 的接入方式

项目只使用 Maven Prefab 方式引入 Oboe，在 `app/build.gradle.kts` 中声明：

```kotlin
implementation("com.google.oboe:oboe:1.9.3")
```

启用 `android.buildFeatures.prefab = true` 后，由 CMake 的 `find_package(oboe REQUIRED CONFIG)` 查找依赖。不要再添加 Oboe Git 子模块，也不要在 `third_party/oboe` 中重复构建另一份源码。

实验性的 AAudio 后端使用 Android NDK 提供的 `<aaudio/AAudio.h>` 和系统 `aaudio` 库，不额外下载或引入第三方库。当前 FIR 重采样器由 Kotlin 实现，没有引入 SoundTouch 或 SpeexDSP 源码依赖。

## 构建项目

Linux / macOS：

```bash
./gradlew --no-daemon assembleDebug assembleRelease bundleRelease
```

Windows：

```bat
gradlew.bat --no-daemon assembleDebug
```

项目已提交 Gradle Wrapper 文件。若调整 Gradle 版本，应重新生成并一并提交 Wrapper 文件：

```bash
gradle wrapper --gradle-version 8.9
git add gradlew gradlew.bat gradle/wrapper
git commit -m "更新 Gradle Wrapper"
```

## 自动构建与检查

工作流位于 `.github/workflows/android-ci.yml`。GitHub Actions 会自动：

1. 检出代码并配置 JDK 17、Android SDK、NDK 和 CMake。
2. 执行 `scripts/verify_audio_recovery.py`，检查音频输出恢复相关的源码约束。
3. 生成 Release 运行时依赖的第三方许可证报告。
4. 构建 Debug APK、Release APK 和 Android App Bundle（AAB）。
5. 检查安装包中是否包含要求的许可证文本、NOTICE、Public Suffix List 数据和登记的原生库。
6. 上传安装包及构建、许可证检查报告。

CI 使用仓库提交的 Gradle Wrapper，不会在流水线中另行安装 Gradle 发行版或重新生成 Wrapper。构建成功不代表所有设备上的音频路由和蓝牙行为均已完成实机验证。

## 实机验证建议

发布前建议在扬声器、有线耳机和蓝牙设备上检查：

- 44.1 kHz、48 kHz、96 kHz 及更高采样率音频的音高、速度和稳定性。
- 单声道、多声道以及 PCM 16-bit、Float、打包 24-bit 输出。
- FLAC、OGG、AAC 等常见格式的播放。
- 连续切歌、拖动进度、暂停恢复、单曲循环和 AutoMix 过渡。
- Oboe、AAudio、AudioTrack 之间的切换，以及设备断开后的恢复。
- 音频焦点变化、其他应用抢占、降低音量和恢复播放。
- 高峰值音频下的限幅表现，以及不同响度曲目之间的音量一致性。
- 输出不可用时的提示、手动重试，以及暂停状态下恢复不会意外开始播放。

CI 通过只能说明自动化检查和构建步骤成功，不能代替上述真机测试。

## 许可证与第三方声明

SonicMix 自有代码采用 [Apache License 2.0](LICENSE)。

第三方库、构建工具及相关资源仍归各自作者所有，并遵循其各自许可证和署名要求。请阅读：

- [第三方依赖版本清单](THIRD_PARTY_DEPENDENCIES.md)
- [第三方版权与许可证声明](THIRD_PARTY_NOTICES.md)

第三方声明也会随应用安装包一同分发。新增依赖、复制或改编第三方代码、加入素材或二进制文件时，请先确认来源与许可证，并补充对应声明。
