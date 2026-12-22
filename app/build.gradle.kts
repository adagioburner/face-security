plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
    id("org.jetbrains.kotlin.plugin.compose")
}

// CI passes its run number and the commit, so every build has its own version and Android lets a
// build with a higher number replace one with a lower number. A build on a developer's machine is
// build 1 of "local".
val buildNumberText = findProperty("buildNumber") as String?
val buildNumber = buildNumberText?.toIntOrNull()?.takeIf { it > 0 }
    ?: if (System.getenv("CI") == null) 1 else throw GradleException("CI must pass a positive buildNumber, got '$buildNumberText'.")
val gitSha = (findProperty("gitSha") as String?)?.takeIf { it.isNotBlank() } ?: "local"

// GitHub restarts the run number at 1 when the workflow file is renamed or replaced. If that ever
// happens, raise this to the last version code that was published, so new builds still install
// over the app on the phone.
val versionCodeOffset = 0

android {
    namespace = "io.github.adagioburner.facesecurity"
    compileSdk = 35

    defaultConfig {
        applicationId = "io.github.adagioburner.facesecurity"
        minSdk = 28 // GLOBAL_ACTION_LOCK_SCREEN needs Android 9
        targetSdk = 35
        versionCode = versionCodeOffset + buildNumber
        versionName = "0.3.$buildNumber ($gitSha)"
    }

    // Release signing comes from environment variables (set from GitHub secrets in CI),
    // so the key never lives in the repository.
    val keystorePath = System.getenv("SIGNING_STORE_FILE")
    signingConfigs {
        if (keystorePath != null) {
            create("release") {
                storeFile = file(keystorePath)
                storePassword = System.getenv("SIGNING_STORE_PASSWORD")
                keyAlias = System.getenv("SIGNING_KEY_ALIAS")
                keyPassword = System.getenv("SIGNING_KEY_PASSWORD")
            }
        }
    }

    buildTypes {
        release {
            isMinifyEnabled = false
            if (keystorePath != null) signingConfig = signingConfigs.getByName("release")
        }
        debug {
            // Sign debug builds with the same key when it's available, so any CI build installs over another.
            if (keystorePath != null) signingConfig = signingConfigs.getByName("release")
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
    }
    androidResources {
        noCompress += "tflite"
    }
}

dependencies {
    val camerax = "1.4.2"
    implementation("androidx.core:core-ktx:1.16.0")
    implementation("androidx.activity:activity-compose:1.10.1")
    implementation("androidx.lifecycle:lifecycle-service:2.9.0")
    implementation("androidx.lifecycle:lifecycle-runtime-compose:2.9.0")
    implementation(platform("androidx.compose:compose-bom:2025.05.01"))
    implementation("androidx.compose.ui:ui")
    implementation("androidx.compose.material3:material3")
    implementation("androidx.camera:camera-core:$camerax")
    implementation("androidx.camera:camera-camera2:$camerax")
    implementation("androidx.camera:camera-lifecycle:$camerax")
    implementation("androidx.camera:camera-view:$camerax")
    implementation("com.google.mlkit:face-detection:16.1.7")
    implementation("org.tensorflow:tensorflow-lite:2.17.0")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.10.2")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-guava:1.10.2")

    testImplementation("junit:junit:4.13.2")
}
