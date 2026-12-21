SonicMix 第三方软件声明
========================

SonicMix 自有代码采用 Apache License 2.0，见根目录 `LICENSE`。此许可只适用于 SonicMix 自有代码，不会改变第三方组件各自的许可。

## 本次发布包检查结果

本次检查对象：2026-12-17 的 GitHub Actions 构建产物，分支 `feature/automix-dsp-upgrade`。

- Gradle `releaseRuntimeClasspath` 报告共列出 150 条解析结果；没有发现缺少许可证信息的 Maven 依赖。
- 报告中的 150 条解析结果均对应 Apache License 2.0。Oboe 报告中的许可证名称显示为 “The Oboe License”，但其上游 LICENSE 文件正文是 Apache License 2.0。
- 150 条解析结果包含传递依赖、平台变体和 BOM/约束项，不代表 APK 内有 150 个独立库。具体版本清单见 [THIRD_PARTY_DEPENDENCIES.md](THIRD_PARTY_DEPENDENCIES.md)。
- 已检查 Release APK 和 AAB 的文件清单，发现以下原生库：

| 打包文件 | 来源 / 说明 | 许可证 |
| --- | --- | --- |
| `liboboe.so` | Google Oboe 1.9.3 | Apache License 2.0 |
| `libandroidx.graphics.path.so` | AndroidX Graphics Path 1.0.1 | Apache License 2.0 |
| `libc++_shared.so` | Android NDK 27.2.12479018 的 LLVM libc++ 运行库 | Apache License 2.0 with LLVM Exceptions |
| `libsonicmix.so` | SonicMix 自有 JNI / C++ 代码 | Apache License 2.0，按项目根目录 LICENSE |

以上原生库在 `arm64-v8a` 和 `x86_64` 两种 ABI 下均有打包。

## 随安装包附带的许可证文本

以下完整许可证文本已放入 `app/src/main/assets/third_party_licenses/`，会随 APK/AAB 一起分发：

- `Apache-2.0.txt`：适用于本清单中标记为 Apache-2.0 的第三方组件；Oboe 的上游 LICENSE 正文也采用 Apache 2.0。
- `MPL-2.0.txt`：适用于 OkHttp 包内的 Mozilla Public Suffix List 数据。
- `LLVM-exception.txt`：LLVM libc++ 使用的 Apache 2.0 + LLVM Exceptions 许可文本。

完整第三方声明也随包放在 `assets/THIRD_PARTY_NOTICES.md`。OkHttp 原始包内的 `okhttp3/internal/publicsuffix/NOTICE` 仍保留在 APK/AAB 中，没有用本项目的声明替换。

CI 会在 APK/AAB 构建后检查上述许可证文本、NOTICE、Public Suffix List 数据和已登记的原生库是否确实进入发布包。

## 必须单独说明的第三方声明

### OkHttp / Mozilla Public Suffix List

OkHttp 4.12.0 的 JAR 内含 Mozilla Public Suffix List 数据。该数据不是简单地只按 OkHttp 的 Apache 2.0 许可证处理：

- 数据来源：Public Suffix List，https://publicsuffix.org/list/public_suffix_list.dat
- 数据许可：Mozilla Public License 2.0（MPL-2.0）
- OkHttp 随包提供的声明文件：`okhttp3/internal/publicsuffix/NOTICE`
- 本次 APK 和 AAB 中均检查到了该 NOTICE 文件及 `publicsuffixes.gz` 数据。

分发时请保留包内 NOTICE，并遵守 MPL-2.0 对该数据文件的适用要求。许可证文本：https://mozilla.org/MPL/2.0/

### LLVM libc++

APK/AAB 中包含 `libc++_shared.so`。Android NDK 文档说明该运行库来自 LLVM libc++，适用 Apache License 2.0 with LLVM Exceptions。许可证及例外条款：https://llvm.org/LICENSE.txt

### Google Oboe

- 组件：`com.google.oboe:oboe:1.9.3`
- 上游项目：https://github.com/google/oboe
- 上游 LICENSE：https://github.com/google/oboe/blob/main/LICENSE
- 上游 LICENSE 正文为 Apache License 2.0。

## 直接声明的主要依赖

以下是 app/build.gradle.kts 中直接声明的主要依赖；完整的传递依赖和解析版本见 [THIRD_PARTY_DEPENDENCIES.md](THIRD_PARTY_DEPENDENCIES.md)。

- Google Oboe 1.9.3 — Apache-2.0
- Kotlin Coroutines Android 1.9.0 — Apache-2.0
- AndroidX / Jetpack Compose（Compose BOM 2025.02.00；实际解析版本见完整清单）— Apache-2.0
- Coil Compose 2.7.0 — Apache-2.0
- AndroidX Palette 1.0.0 — Apache-2.0
- AndroidX Media3 1.5.1（ExoPlayer、HLS、UI）— Apache-2.0
- Haze / Haze Materials 1.5.4 — Apache-2.0

## 构建工具与仓库内第三方文件

以下工具仅用于开发、构建或生成报告，不作为应用运行时依赖随 APK/AAB 一起打包：

- Android Gradle Plugin 8.7.3 — Apache-2.0
- Kotlin Gradle plugins 2.1.0 — Apache-2.0
- Gradle 8.9 / Gradle Wrapper（包括仓库中的 `gradle-wrapper.jar` 和 Wrapper 脚本）— Apache-2.0
- Gradle License Report plugin 3.1.6 — Apache-2.0
- Android SDK Platform 35 / Build Tools 35.0.0
- Android NDK 27.2.12479018
- CMake 3.22.1

Gradle Wrapper JAR 是 Gradle 提供的构建工具文件，不是 SonicMix 自有代码，也不会进入 APK/AAB；其许可证由上方随包提供的 Apache-2.0 正文覆盖。Android SDK、NDK 和 CMake 是 CI/开发环境工具，本项目不把它们作为应用组件重新分发。

## 源码与资源目录检查

对当前分支的仓库文件树进行复查后：

- 未发现 `third_party/`、Git 子模块，或额外提交的第三方 JAR、AAR、SO 动态库。
- 未发现单独引入的第三方字体、图片、音频或视频素材文件。
- 应用启动图标使用仓库内的 Android Vector Drawable XML；没有发现额外的图标素材包。
- 原生代码通过 Maven Prefab 使用 Oboe；AAudio、Android、log 等链接项来自 Android NDK / 系统平台，不是另外 vendored 的源码库。

这项检查针对当前仓库可见文件和构建配置；它不能仅凭文件名证明每段自有源码都没有参考或改编第三方代码。新增复制代码、素材或二进制依赖时，仍须补充来源、版权声明和对应许可证。

Android 的 MediaCodec、MediaStore、AAudio 等是系统平台 API，不是本项目另外下载并打包的 Maven 第三方库。

## 版权与分发注意事项

- 第三方代码的版权属于各自上游作者和贡献者。不能把这些版权归给 SonicMix；应保留上游源码、二进制包及 NOTICE 中适用的版权和归属声明。
- Apache-2.0 组件的许可证和上游 NOTICE（如有）应按 Apache-2.0 的分发要求保留。根目录 `LICENSE` 是 SonicMix 自有代码的许可证，不代替第三方组件的许可证或 NOTICE。
- MPL-2.0 适用于 OkHttp 包内的 Public Suffix List 数据；不要把它误写成整个 SonicMix 或整个 OkHttp 都采用 MPL。
- 每次升级依赖或改变 native 打包内容后，应重新生成 CI 许可证报告，并重新检查 APK/AAB 内的原生库及 NOTICE。
- 许可证扫描只能识别依赖元数据和可发现的声明，不能自动证明每个上游版权声明都已完整收集。发布前仍应保留并核对各上游发行包中的 LICENSE / NOTICE 文件。

## 人声检测

- `yamnet.tflite`（Google YAMNet，经 MediaPipe 发布）：Apache License 2.0。
- LiteRT 1.4.0：Apache License 2.0。
