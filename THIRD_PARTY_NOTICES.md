SonicMix — Third-Party Software Notices
==========================================

This file records third-party components explicitly declared in
app/build.gradle.kts on the branch where this notice was prepared.
It is an initial direct-dependency inventory, NOT yet a complete
resolved-runtime inventory. Gradle plugin, build-tool, transitive,
platform, and packaged native dependency metadata must also be
audited before claiming that every shipped component is listed.

Direct runtime dependencies currently declared
-----------------------------------------------

1. Google Oboe — com.google.oboe:oboe:1.9.3
   Copyright: Google and Oboe contributors
   License: Apache License 2.0
   Source: https://github.com/google/oboe
   License text: https://github.com/google/oboe/blob/main/LICENSE

2. Kotlin Coroutines — org.jetbrains.kotlinx:kotlinx-coroutines-android:1.9.0
   Copyright: JetBrains s.r.o. and Kotlin Programming Language contributors
   License: Apache License 2.0
   Source: https://github.com/Kotlin/kotlinx.coroutines
   License text: https://github.com/Kotlin/kotlinx.coroutines/blob/master/LICENSE.txt

3. AndroidX / Jetpack Compose
   Declared artifacts include:
   - androidx.compose:compose-bom:2025.02.00 (BOM/platform constraint)
   - androidx.activity:activity-compose:1.10.0
   - androidx.core:core-ktx:1.15.0
   - androidx.lifecycle:lifecycle-viewmodel-ktx:2.8.7
   - androidx.compose.ui:ui
   - androidx.compose.ui:ui-tooling-preview
   - androidx.compose.foundation:foundation
   - androidx.compose.material3:material3
   - androidx.compose.material:material-icons-extended
   Copyright: The Android Open Source Project / respective AndroidX contributors
   License: Generally Apache License 2.0; verify each resolved artifact's
   embedded metadata and notices for the exact shipped versions.
   Source: https://developer.android.com/jetpack/androidx
   License information: https://source.android.com/license

4. Coil — io.coil-kt:coil-compose:2.7.0
   Copyright: Coil contributors
   License: Apache License 2.0
   Source: https://github.com/coil-kt/coil
   License text: https://github.com/coil-kt/coil/blob/main/LICENSE.txt

5. AndroidX Palette — androidx.palette:palette-ktx:1.0.0
   Copyright: AndroidX contributors
   License: Apache License 2.0
   Source: https://developer.android.com/jetpack/androidx

6. AndroidX Media3 — androidx.media3:media3-exoplayer:1.5.1,
   androidx.media3:media3-exoplayer-hls:1.5.1,
   androidx.media3:media3-ui:1.5.1
   Copyright: The Android Open Source Project / AndroidX contributors
   License: Apache License 2.0
   Source: https://github.com/androidx/media
   License information: https://source.android.com/license

7. Haze — dev.chrisbanes.haze:haze:1.5.4,
   dev.chrisbanes.haze:haze-materials:1.5.4
   Copyright: Chris Banes and Haze contributors
   License: Apache License 2.0 (confirm against the exact published artifact)
   Source: https://github.com/chrisbanes/haze

Build-time tools and platform APIs
----------------------------------

- Android Gradle Plugin: com.android.application 8.7.3
- Kotlin Gradle plugins: 2.1.0
- Gradle Wrapper: 8.9
- Android SDK Platform / Build Tools: 35 / 35.0.0
- Android NDK: 27.2.12479018
- CMake: 3.22.1
- Gradle License Report plugin: com.github.jk1.dependency-license-report 3.1.6
  License: Apache License 2.0 (build-time reporting tool; not shipped in the app)
  Source: https://github.com/jk1/Gradle-License-Report
- Android platform APIs used by the app include MediaCodec, MediaStore,
  AAudio and Android framework APIs. These are platform/toolchain components,
  not all bundled third-party libraries; their respective terms apply.

Important scope notes
--------------------

- This project license applies to original SonicMix-authored work only.
  It does not relicense third-party components or override their terms.
- Each dependency's own LICENSE, NOTICE, copyright, patent and attribution
  notices remain controlling for that component.
- This inventory is based on direct declarations, not a completed dependency
  resolution. Before distributing APK/AAB binaries, run the CI license-report task and
  review its generated HTML/CSV for the complete releaseRuntimeClasspath.
  Also inspect the final APK/AAB and native/package inventory for embedded
  components and NOTICE files that Gradle metadata cannot discover. Add every component
  that is actually redistributed, its exact version, copyright holder,
  SPDX identifier, and required notices here.
- Do not infer a license from a project name or assume all transitive
  dependencies share the same license.
