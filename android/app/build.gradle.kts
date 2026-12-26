import java.time.LocalDateTime
import java.time.format.DateTimeFormatter

plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
    id("org.jetbrains.kotlin.plugin.compose")
}

android {
    namespace = "nl.neverhealth.loop"
    compileSdk = 35

    defaultConfig {
        applicationId = "nl.neverhealth.loop"
        minSdk = 33 // Polar BLE SDK requirement
        targetSdk = 35
        versionCode = 25
        // The build time in the name: the phone's state snapshot then tells which APK is installed.
        versionName = "0.18.1+" + LocalDateTime.now().format(DateTimeFormatter.ofPattern("yyyyMMdd.HHmm"))
    }

    buildTypes {
        release {
            // The SDK's model classes are serialised by reflection (Gson): keep everything.
            isMinifyEnabled = false
        }
    }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    kotlinOptions {
        jvmTarget = "17"
    }
    buildFeatures {
        compose = true
        buildConfig = true
    }
    packaging {
        resources.excludes += setOf("META-INF/INDEX.LIST", "META-INF/io.netty.versions.properties")
    }
    testOptions {
        unitTests.isReturnDefaultValues = true
        unitTests.isIncludeAndroidResources = true
        unitTests.all {
            // The score test cases that scores.py on the laptop also runs.
            it.systemProperty("nh.scoreCases", rootProject.file("../tests/fixtures/scores").path)
            // Screenshots of the screens (Roborazzi), only on request: ./gradlew :app:testDebugUnitTest -Pscreenshots
            // Optional real data for them: -Psample=/path/to/data/raw (never committed).
            if (project.hasProperty("screenshots")) {
                it.systemProperty("roborazzi.test.record", "true")
                // One JVM for each class: a test that changes the palette invalidates the old screens of the other classes, and
                // ShowcaseTest then never gets idle.
                it.setForkEvery(1)
                it.systemProperty("nh.screenshots", project.layout.buildDirectory.dir("screenshots").get().asFile.path)
                project.findProperty("sample")?.let { dir -> it.systemProperty("nh.sample", dir.toString()) }
                project.findProperty("sampleNow")?.let { t -> it.systemProperty("nh.sampleNow", t.toString()) }
                // The images of the documentation (ShowcaseTest): write docs/images/, or compare with it (-Pshowcase=check).
                it.systemProperty("nh.showcase.docs", rootProject.file("../docs/images").path)
                it.systemProperty("nh.showcase.made", project.layout.buildDirectory.dir("showcase").get().asFile.path)
                if (project.findProperty("showcase") == "check") it.systemProperty("nh.showcase.check", "true")
                // Gradle does not know these images. Without this line, it skips the test when only an image is missing.
                it.outputs.upToDateWhen { false }
            } else {
                it.exclude("**/*ScreenshotTest*", "**/*ShowcaseTest*")
            }
            // The parity check of the scores with the laptop, only on request: -Pparity=DIR (see ScoreParityTest).
            val parity = project.findProperty("parity")
            if (parity != null) {
                it.systemProperty("nh.parity", parity.toString())
                project.findProperty("sampleNow")?.let { t -> it.systemProperty("nh.sampleNow", t.toString()) }
            } else {
                it.exclude("**/*ParityTest*")
            }
        }
    }
}

// A release has a fixed version name, the same as its tag. Only the debug build keeps the build time in the name.
androidComponents {
    onVariants(selector().withBuildType("release")) { variant ->
        variant.outputs.forEach { it.versionName.set(it.versionName.get().substringBefore("+")) }
    }
}

dependencies {
    implementation("com.github.polarofficial:polar-ble-sdk:9.0.0")
    // The SDK declares these as runtime-only; we use them directly.
    implementation("com.google.protobuf:protobuf-javalite:3.25.8")
    implementation("com.google.code.gson:gson:2.11.0")
    implementation("com.squareup.okhttp3:okhttp:4.12.0")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.10.2")

    // libsodium sealed boxes, same format as the laptop (PyNaCl).
    implementation("com.goterl:lazysodium-android:5.2.0@aar") // 5.2.0: libsodium aligned to 16 KB pages
    implementation("net.java.dev.jna:jna:5.14.0@aar")

    implementation("androidx.core:core-ktx:1.15.0")
    implementation("androidx.work:work-runtime-ktx:2.10.0")
    implementation("androidx.activity:activity-compose:1.9.3")
    implementation(platform("androidx.compose:compose-bom:2024.12.01"))
    implementation("androidx.compose.ui:ui")
    implementation("androidx.compose.material3:material3")

    testImplementation("junit:junit:4.13.2")
    // Screenshots of the screens on the JVM, without a phone. Roborazzi 1.61+ needs Kotlin 2.3.
    testImplementation("org.robolectric:robolectric:4.18.1")
    testImplementation("io.github.takahirom.roborazzi:roborazzi:1.60.0")
    testImplementation("io.github.takahirom.roborazzi:roborazzi-compose:1.60.0")
    testImplementation("androidx.compose.ui:ui-test-junit4")
    // SyncLoopTest runs the real WorkManager. These are the versions that WorkManager and Compose bring already.
    testImplementation("androidx.room:room-runtime:2.6.1")
    testImplementation("androidx.lifecycle:lifecycle-service:2.8.3")
    debugImplementation("androidx.compose.ui:ui-test-manifest")
    // JVM build of libsodium so the sealing code can be tested off-device.
    testImplementation("com.goterl:lazysodium-java:5.1.4")
    testImplementation("net.java.dev.jna:jna:5.14.0")
}
