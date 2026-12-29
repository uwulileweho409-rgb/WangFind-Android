plugins {
    alias(libs.plugins.android.application)
    alias(libs.plugins.kotlin.android)
    alias(libs.plugins.kotlin.compose)
}

val signingInputs = listOf(
    "WF_KEYSTORE", "WF_STORE_PASSWORD", "WF_KEY_ALIAS", "WF_KEY_PASSWORD"
).associateWith { providers.environmentVariable(it).orNull }
val hasSigner = signingInputs.values.all { !it.isNullOrBlank() }
require(hasSigner || signingInputs.values.all { it.isNullOrBlank() }) {
    "Signing configuration is incomplete. Provide all four WF_ variables together."
}

// Opt-in only. The measured app includes the same render harness and synthetic data
// as debug. It uses a disposable debug identity, never the private delivery key.
val measureFrames = providers.gradleProperty("wfMeasure").orNull == "true"
require(!measureFrames || !hasSigner) { "Private signing inputs are not permitted in measurements." }
val measureSources = layout.buildDirectory.dir("generated/wf-measure")
val syncMeasureHarness = tasks.register<Sync>("syncMeasureHarness") {
    from("src/androidTest/java") {
        include("com/wangfind/android/benchmark/RenderHarness.kt")
        include("com/wangfind/android/index/SyntheticIndexEntry.kt")
    }
    into(measureSources)
}
val hostScreens = providers.gradleProperty("wfHostScreens").orNull == "true"
val screenWidths = providers.gradleProperty("wfMatrix").orNull ?: "393"
val offlineSdks = providers.environmentVariable("WF_ROBOLECTRIC_SDKS").orNull
val captures = layout.buildDirectory.dir("reports/wf-host-screens")

android {
    if (providers.gradleProperty("wfOpsBench").orNull == "true") {
        sourceSets.getByName("test").java.srcDir("src/opsBench/java")
    }
    if (hostScreens) {
        sourceSets.getByName("test").java.srcDir("src/androidTest/java/com/wangfind/android/ui")
        sourceSets.getByName("test").java.srcDir("src/hostScreens/java")
    }
    // Experimental search SQL is shared by the two test runners only.
    sourceSets.getByName("test").java.srcDir("src/searchPlanTest/java")
    if (!measureFrames) sourceSets.getByName("androidTest").java.srcDir("src/searchPlanTest/java")
    namespace = "com.wangfind.android"
    compileSdk = 35

    defaultConfig {
        applicationId = "com.wangfind.android"
        minSdk = 26
        targetSdk = 35
        versionCode = 15
        versionName = "0.1.0-dev15"
        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
        vectorDrawables.useSupportLibrary = true
    }

    signingConfigs {
        if (hasSigner) {
            create("persistent") {
                storeFile = file(signingInputs.getValue("WF_KEYSTORE")!!)
                storePassword = signingInputs.getValue("WF_STORE_PASSWORD")
                keyAlias = signingInputs.getValue("WF_KEY_ALIAS")
                keyPassword = signingInputs.getValue("WF_KEY_PASSWORD")
            }
        }
    }

    buildTypes {
        getByName("release") {
            if (hasSigner) signingConfig = signingConfigs.getByName("persistent")
            isMinifyEnabled = true
            isShrinkResources = true
            proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"), "proguard-rules.pro")
        }
        if (measureFrames) {
            create("measure") {
                initWith(getByName("release"))
                isDebuggable = false
                proguardFiles("measure-rules.pro")
                signingConfig = signingConfigs.getByName("debug")
                matchingFallbacks += "release"
            }
        }
    }
    if (measureFrames) {
        testBuildType = "measure"
        sourceSets.getByName("measure").java.srcDir(measureSources)
        // The driver crosses the APK boundary using only the Java bridge. Keep all
        // normal Compose tests and debug seams out of the minified measurement.
        sourceSets.getByName("androidTest").java.setSrcDirs(emptyList<File>())
    }

    buildFeatures {
        compose = true
        buildConfig = true
    }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    testOptions {
        unitTests.isIncludeAndroidResources = true
        unitTests.all {
            it.maxHeapSize = "2048m"
            if (hostScreens) {
                it.systemProperty("wfHostScreens", captures.get().asFile.absolutePath)
                it.systemProperty("wfCapture", "true")
                it.systemProperty("wfMatrix", screenWidths)
                it.systemProperty("robolectric.graphicsMode", "NATIVE")
                it.outputs.dir(captures)
            }
            if (offlineSdks != null) {
                it.systemProperty("robolectric.dependency.dir", offlineSdks)
            } else {
                it.systemProperty("robolectric.dependency.repo.url", "https://repo.maven.apache.org/maven2")
            }
        }
    }
    lint {
        abortOnError = true
        checkReleaseBuilds = true
    }
}

kotlin {
    jvmToolchain(17)
    if (measureFrames) sourceSets.getByName("androidTest").kotlin.setSrcDirs(emptyList<File>())
}

if (measureFrames) {
    tasks.matching { it.name == "preMeasureBuild" || it.name == "compileMeasureKotlin" }
        .configureEach { dependsOn(syncMeasureHarness) }
}

dependencies {
    implementation(libs.androidx.core)
    implementation(libs.androidx.activity)
    implementation(libs.androidx.lifecycle.runtime)
    implementation(libs.androidx.lifecycle.viewmodel)
    implementation(libs.androidx.work)
    implementation(libs.coroutines)
    implementation(platform(libs.compose.bom))
    implementation(libs.compose.ui)
    implementation(libs.compose.foundation)
    implementation(libs.compose.material)
    implementation(libs.compose.icons)
    implementation(libs.compose.preview)
    debugImplementation(libs.compose.tooling)
    debugImplementation(libs.compose.manifest)

    if (hostScreens) {
        testImplementation(platform(libs.compose.bom))
        testImplementation(libs.compose.test)
        testImplementation(libs.androidx.runner)
    }
    testImplementation(libs.junit)
    testImplementation(libs.androidx.test)
    testImplementation(libs.androidx.junit)
    testImplementation(libs.robolectric)
    androidTestImplementation(platform(libs.compose.bom))
    androidTestImplementation(libs.junit)
    androidTestImplementation(libs.androidx.test)
    androidTestImplementation(libs.androidx.junit)
    androidTestImplementation(libs.androidx.runner)
    if (!measureFrames) androidTestImplementation(libs.compose.test)
}

if (measureFrames) {
    // AndroidX Test references these two annotations. Other classes from the
    // compiler tooling artifact require javax.lang.model, absent on Android.
    // Keep R8's missing-class checks enabled for both APKs.
    val source = configurations.create("driverAnnotationSource") {
        isCanBeConsumed = false
        isTransitive = false
    }
    dependencies.add(source.name, libs.errorprone.annotations)
    val driverAnnotations = tasks.register<Jar>("driverAnnotationsJar") {
        archiveFileName.set("driver-annotations.jar")
        destinationDirectory.set(layout.buildDirectory.dir("generated/measure-annotations"))
        isPreserveFileTimestamps = false
        isReproducibleFileOrder = true
        from(provider { zipTree(source.singleFile) }) {
            include("com/google/errorprone/annotations/CanIgnoreReturnValue.class")
            include("com/google/errorprone/annotations/MustBeClosed.class")
        }
    }
    dependencies.add("androidTestImplementation", files(driverAnnotations))
}
