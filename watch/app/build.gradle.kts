plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
    id("org.jetbrains.kotlin.plugin.compose")
}

android {
    namespace = "io.github.nfsp_ta.wristtrackpad"
    compileSdk = 35

    defaultConfig {
        applicationId = "io.github.nfsp_ta.wristtrackpad"
        minSdk = 33 // Wear OS 4, what the Pixel Watch 2 shipped with
        targetSdk = 35
        versionCode = 4
        versionName = "0.3.1"
    }

    buildTypes {
        release {
            isMinifyEnabled = true
            proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"))
            // Debug key until there's a release key, so it can be sideloaded.
            signingConfig = signingConfigs.getByName("debug")
        }
    }

    buildFeatures { compose = true }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    kotlinOptions { jvmTarget = "17" }
}

tasks.withType<Test>().configureEach {
    maxParallelForks = 2
    testLogging { events("passed", "failed", "standardOut") }
    // The end-to-end test runs the real daemon.
    inputs.file(rootProject.file("../daemon/wrist_trackpad.py"))
    systemProperty("daemon", rootProject.file("../daemon/wrist_trackpad.py").absolutePath)
}

dependencies {
    implementation(platform("androidx.compose:compose-bom:2024.12.01"))
    implementation("androidx.compose.ui:ui")
    implementation("androidx.compose.foundation:foundation")
    implementation("androidx.activity:activity-compose:1.9.3")
    implementation("androidx.wear.compose:compose-material:1.4.1")
    implementation("androidx.wear.compose:compose-foundation:1.4.1")
    testImplementation("junit:junit:4.13.2")
}
