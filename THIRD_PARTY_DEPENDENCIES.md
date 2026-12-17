# SonicMix 第三方依赖清单

本清单根据 2026-12-17 的 GitHub Actions 构建产物生成，来源是应用模块的 `releaseRuntimeClasspath` 许可证报告。

- 共记录 **150 条解析结果**。
- 报告中的 150 条记录均能识别为 **Apache License 2.0**；其中 Oboe 的 POM 标签名称不同，但其上游 LICENSE 文件实际为 Apache 2.0。
- 这些记录包含传递依赖、Android 平台变体、Compose 变体和 BOM/约束项；**150 条不等于 APK 内有 150 个独立运行库**。实际打包内容以 APK/AAB 检查为准。
- 下列版本是本次构建解析到的版本。依赖升级后应以新一轮 CI 报告为准。

## 已解析依赖

- `androidx.activity`（3）：`activity:1.10.1`、`activity-compose:1.10.1`、`activity-ktx:1.10.1`
- `androidx.annotation`（3）：`annotation:1.8.1`、`annotation-experimental:1.4.1`、`annotation-jvm:1.8.1`
- `androidx.appcompat`（1）：`appcompat-resources:1.6.1`
- `androidx.arch.core`（2）：`core-common:2.2.0`、`core-runtime:2.2.0`
- `androidx.autofill`（1）：`autofill:1.0.0`
- `androidx.collection`（3）：`collection:1.4.4`、`collection-jvm:1.4.4`、`collection-ktx:1.4.4`
- `androidx.compose`（1）：`compose-bom:2025.02.00`
- `androidx.compose.animation`（4）：`animation:1.7.8`、`animation-android:1.7.8`、`animation-core:1.7.8`、`animation-core-android:1.7.8`
- `androidx.compose.foundation`（4）：`foundation:1.7.8`、`foundation-android:1.7.8`、`foundation-layout:1.7.8`、`foundation-layout-android:1.7.8`
- `androidx.compose.material`（6）：`material-icons-core:1.7.8`、`material-icons-core-android:1.7.8`、`material-icons-extended:1.7.8`、`material-icons-extended-android:1.7.8`、`material-ripple:1.7.8`、`material-ripple-android:1.7.8`
- `androidx.compose.material3`（2）：`material3:1.3.1`、`material3-android:1.3.1`
- `androidx.compose.runtime`（4）：`runtime:1.7.8`、`runtime-android:1.7.8`、`runtime-saveable:1.7.8`、`runtime-saveable-android:1.7.8`
- `androidx.compose.ui`（14）：`ui:1.7.8`、`ui-android:1.7.8`、`ui-geometry:1.7.8`、`ui-geometry-android:1.7.8`、`ui-graphics:1.7.8`、`ui-graphics-android:1.7.8`、`ui-text:1.7.8`、`ui-text-android:1.7.8`、`ui-tooling-preview:1.7.8`、`ui-tooling-preview-android:1.7.8`、`ui-unit:1.7.8`、`ui-unit-android:1.7.8`、`ui-util:1.7.8`、`ui-util-android:1.7.8`
- `androidx.concurrent`（1）：`concurrent-futures:1.1.0`
- `androidx.core`（3）：`core:1.15.0`、`core-ktx:1.15.0`、`core-viewtree:1.0.0`
- `androidx.customview`（2）：`customview:1.0.0`、`customview-poolingcontainer:1.0.0`
- `androidx.documentfile`（1）：`documentfile:1.0.0`
- `androidx.emoji2`（1）：`emoji2:1.3.0`
- `androidx.exifinterface`（1）：`exifinterface:1.3.7`
- `androidx.graphics`（1）：`graphics-path:1.0.1`
- `androidx.interpolator`（1）：`interpolator:1.0.0`
- `androidx.legacy`（1）：`legacy-support-core-utils:1.0.0`
- `androidx.lifecycle`（17）：`lifecycle-common:2.8.7`、`lifecycle-common-java8:2.8.7`、`lifecycle-common-jvm:2.8.7`、`lifecycle-livedata:2.8.7`、`lifecycle-livedata-core:2.8.7`、`lifecycle-livedata-core-ktx:2.8.7`、`lifecycle-process:2.8.7`、`lifecycle-runtime:2.8.7`、`lifecycle-runtime-android:2.8.7`、`lifecycle-runtime-compose:2.8.7`、`lifecycle-runtime-compose-android:2.8.7`、`lifecycle-runtime-ktx:2.8.7`、`lifecycle-runtime-ktx-android:2.8.7`、`lifecycle-viewmodel:2.8.7`、`lifecycle-viewmodel-android:2.8.7`、`lifecycle-viewmodel-ktx:2.8.7`、`lifecycle-viewmodel-savedstate:2.8.7`
- `androidx.loader`（1）：`loader:1.0.0`
- `androidx.localbroadcastmanager`（1）：`localbroadcastmanager:1.0.0`
- `androidx.media`（1）：`media:1.7.0`
- `androidx.media3`（9）：`media3-common:1.5.1`、`media3-container:1.5.1`、`media3-database:1.5.1`、`media3-datasource:1.5.1`、`media3-decoder:1.5.1`、`media3-exoplayer:1.5.1`、`media3-exoplayer-hls:1.5.1`、`media3-extractor:1.5.1`、`media3-ui:1.5.1`
- `androidx.palette`（2）：`palette:1.0.0`、`palette-ktx:1.0.0`
- `androidx.print`（1）：`print:1.0.0`
- `androidx.profileinstaller`（1）：`profileinstaller:1.4.0`
- `androidx.recyclerview`（1）：`recyclerview:1.3.0`
- `androidx.savedstate`（2）：`savedstate:1.2.1`、`savedstate-ktx:1.2.1`
- `androidx.startup`（1）：`startup-runtime:1.1.1`
- `androidx.tracing`（1）：`tracing:1.2.0`
- `androidx.vectordrawable`（2）：`vectordrawable:1.1.0`、`vectordrawable-animated:1.1.0`
- `androidx.versionedparcelable`（1）：`versionedparcelable:1.1.1`
- `com.google.accompanist`（1）：`accompanist-drawablepainter:0.32.0`
- `com.google.guava`（3）：`failureaccess:1.0.2`、`guava:33.3.1-android`、`listenablefuture:9999.0-empty-to-avoid-conflict-with-guava`
- `com.google.oboe`（1）：`oboe:1.9.3`
- `com.squareup.okhttp3`（1）：`okhttp:4.12.0`
- `com.squareup.okio`（2）：`okio:3.9.0`、`okio-jvm:3.9.0`
- `dev.chrisbanes.haze`（4）：`haze:1.5.4`、`haze-android:1.5.4`、`haze-materials:1.5.4`、`haze-materials-android:1.5.4`
- `io.coil-kt`（4）：`coil:2.7.0`、`coil-base:2.7.0`、`coil-compose:2.7.0`、`coil-compose-base:2.7.0`
- `org.jetbrains`（1）：`annotations:23.0.0`
- `org.jetbrains.androidx.lifecycle`（4）：`lifecycle-common:2.8.4`、`lifecycle-runtime:2.8.4`、`lifecycle-runtime-compose:2.8.4`、`lifecycle-viewmodel:2.8.4`
- `org.jetbrains.compose.animation`（2）：`animation:1.7.3`、`animation-core:1.7.3`
- `org.jetbrains.compose.annotation-internal`（1）：`annotation:1.7.3`
- `org.jetbrains.compose.collection-internal`（1）：`collection:1.7.3`
- `org.jetbrains.compose.foundation`（2）：`foundation:1.7.3`、`foundation-layout:1.7.3`
- `org.jetbrains.compose.material`（2）：`material-icons-core:1.7.3`、`material-ripple:1.7.3`
- `org.jetbrains.compose.material3`（1）：`material3:1.7.3`
- `org.jetbrains.compose.runtime`（2）：`runtime:1.7.3`、`runtime-saveable:1.7.3`
- `org.jetbrains.compose.ui`（6）：`ui:1.7.3`、`ui-geometry:1.7.3`、`ui-graphics:1.7.3`、`ui-text:1.7.3`、`ui-unit:1.7.3`、`ui-util:1.7.3`
- `org.jetbrains.kotlin`（5）：`kotlin-bom:1.8.0`、`kotlin-stdlib:2.1.0`、`kotlin-stdlib-common:2.1.0`、`kotlin-stdlib-jdk7:1.9.0`、`kotlin-stdlib-jdk8:1.9.0`
- `org.jetbrains.kotlinx`（6）：`atomicfu:0.23.2`、`atomicfu-jvm:0.23.2`、`kotlinx-coroutines-android:1.9.0`、`kotlinx-coroutines-bom:1.9.0`、`kotlinx-coroutines-core:1.9.0`、`kotlinx-coroutines-core-jvm:1.9.0`

## 许可证说明

本次报告中所有上述 Maven 解析项均归入 Apache License 2.0。各项目的版权归其各自作者及贡献者所有，不能将其版权归属写成 SonicMix。请同时保留各上游项目随源码或二进制包提供的版权与 NOTICE 信息。

本清单是本次构建的解析快照，不代表今后版本永远不变。完整 HTML/CSV 报告由 Android CI 的构建产物保存。
