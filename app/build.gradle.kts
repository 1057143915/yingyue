plugins {
    alias(libs.plugins.android.application)
    alias(libs.plugins.kotlin.android)
    alias(libs.plugins.kotlin.serialization)
}

android {
    namespace = "org.maocide.undeadwallpaper"
    compileSdk = 36

    defaultConfig {
        applicationId = "com.yingyue.wallpaper"
        minSdk = 31
        targetSdk = 36
        versionCode = 42
        versionName = "1.8.3"

        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"

        // Dynamically compute the size of the default asset to prevent manual mismatch errors
        val defaultAssetFile = file("src/main/res/raw/zombillie_default.mp4")
        require(defaultAssetFile.isFile && defaultAssetFile.length() > 0) {
            "Default asset missing or empty: $defaultAssetFile"
        }
        buildConfigField("Long", "DEFAULT_ASSET_SIZE", "${defaultAssetFile.length()}L")
    }

    buildTypes {
        release {
            // Signed with the same debug key that was used for the debug builds so the release
            // APK installs as an in-place update (keeps the user's playlist/progress/permissions).
            signingConfig = signingConfigs.getByName("debug")
            isMinifyEnabled = true
            isShrinkResources = true
            proguardFiles(
                getDefaultProguardFile("proguard-android-optimize.txt"),
                "proguard-rules.pro"
            )
        }
    }
    compileOptions {

        sourceCompatibility = JavaVersion.VERSION_11
        targetCompatibility = JavaVersion.VERSION_11
    }
    kotlinOptions {
        jvmTarget = "11"
    }
    buildFeatures {
        viewBinding = true
        buildConfig = true
    }
    packaging {
        resources {
            // kotlinx-coroutines debug-agent probes: only used when a debugger attaches the agent.
            excludes += "DebugProbesKt.bin"
        }
    }
}

dependencies {
    implementation(libs.androidx.media3.exoplayer)

    implementation(libs.androidx.core.ktx)
    implementation(libs.androidx.appcompat)
    implementation(libs.material)
    implementation(libs.androidx.constraintlayout)
    implementation(libs.androidx.navigation.fragment.ktx)
    implementation(libs.androidx.navigation.ui.ktx)

    implementation(libs.kotlinx.coroutines.core)
    implementation(libs.kotlinx.coroutines.android)
    implementation(libs.kotlinx.serialization.json)
    implementation(libs.androidx.lifecycle.runtime.ktx)
    implementation(libs.androidx.recyclerview)

    constraints {
        // Transitive only (core/appcompat). Held at the version 1.5.3 was soaked with.
        implementation(libs.androidx.collection)
    }

    testImplementation(libs.junit)
    androidTestImplementation(libs.androidx.junit)
    androidTestImplementation(libs.androidx.espresso.core)
}