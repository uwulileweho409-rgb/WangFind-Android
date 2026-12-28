# Third-party notices

GPL-3.0-only applies to original WangFind code. Third-party components retain their respective licenses. Upstream file managers were evaluated as references only. No application source, logos or prebuilt APKs from those projects are included.

- Gradle wrapper scripts and JAR from [Gradle v8.9.0](https://github.com/gradle/gradle/tree/v8.9.0), copyright the original authors. See [Gradle's license text](licenses/Gradle.txt). The project selects the final 8.9 binary distribution and pins its SHA-256.
- AndroidX, Jetpack Compose, Material icons and WorkManager from Google and the Android Open Source Project, Apache License 2.0, subject to component-specific notices.
- Kotlin standard library and kotlinx.coroutines, JetBrains and contributors, Apache License 2.0.
- Offline pinyin data derived from the Unicode Character Database, Unicode 16.0.0 kMandarin. Copyright Unicode, Inc. The generated lookup and the accompanying Unicode License v3 are kept under app/src/main/assets. No remote transliteration service is used.
- [Guava ListenableFuture 1.0](https://central.sonatype.com/artifact/com.google.guava/listenablefuture/1.0), Google and contributors. Apache License 2.0 via guava-parent 26.0-android. See the [Apache 2.0 terms](licenses/Apache-2.0.txt).
- JUnit 4, AndroidX Test, Robolectric and their transitive dependencies are testing tools only.
- [Error Prone annotations 2.28.0](https://github.com/google/error-prone/tree/v2.28.0/annotations), Google and contributors, Apache License 2.0. Used by the optimized instrumentation driver only.

Before distributing binaries, review the resolved releaseRuntimeClasspath and the notices in the actual artifacts. Include required notices and corresponding source alongside the matching build. The build and test tools listed here are not all runtime dependencies.
