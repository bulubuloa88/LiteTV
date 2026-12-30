plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

android {
    namespace = "com.litetv.iptv"
    compileSdk = 34

    defaultConfig {
        applicationId = "com.litetv.iptv"
        minSdk = 21
        targetSdk = 34
        // [v1.0.4] Tăng versionCode/versionName cho bản fix lỗi mất trỏ remote khi cuộn cột Nhóm kênh
        versionCode = 5
        versionName = "1.0.4"

        vectorDrawables.useSupportLibrary = true
    }

    buildTypes {
        release {
            isMinifyEnabled = true
            isShrinkResources = true
            proguardFiles(
                getDefaultProguardFile("proguard-android-optimize.txt"),
                "proguard-rules.pro"
            )
            signingConfig = signingConfigs.getByName("debug")
        }
        debug {
            isMinifyEnabled = false
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
        // [v1.0.3] Bật desugaring theo yêu cầu của thư viện media3-ffmpeg-decoder
        isCoreLibraryDesugaringEnabled = true
    }

    kotlinOptions {
        jvmTarget = "17"
    }

    buildFeatures {
        viewBinding = true
    }

    packaging {
        resources {
            excludes += "/META-INF/{AL2.0,LGPL2.1}"
        }
    }
}

dependencies {
    // [v1.0.3] Thư viện hỗ trợ desugaring cho media3-ffmpeg-decoder
    coreLibraryDesugaring("com.android.tools:desugar_jdk_libs:2.0.4")
    // [v1.0.3] Chuyển sang Media3 1.3.1 để khớp bản FFmpeg decoder tương thích compileSdk 34
    val media3Version = "1.3.1"

    implementation("androidx.core:core-ktx:1.13.1")
    implementation("androidx.appcompat:appcompat:1.7.0")
    implementation("androidx.recyclerview:recyclerview:1.3.2")
    implementation("androidx.constraintlayout:constraintlayout:2.1.4")
    implementation("androidx.lifecycle:lifecycle-runtime-ktx:2.8.4")
    implementation("androidx.tvprovider:tvprovider:1.0.0")
    implementation("androidx.leanback:leanback:1.0.0")

    // Media3 ExoPlayer (DASH/MPD, HLS, RTSP, Progressive/UDP, OkHttp)
    implementation("androidx.media3:media3-exoplayer:$media3Version")
    implementation("androidx.media3:media3-exoplayer-dash:$media3Version")
    implementation("androidx.media3:media3-exoplayer-hls:$media3Version")
    implementation("androidx.media3:media3-exoplayer-rtsp:$media3Version")
    implementation("androidx.media3:media3-datasource-okhttp:$media3Version")
    implementation("androidx.media3:media3-ui:$media3Version")
    implementation("androidx.media3:media3-common:$media3Version")

    // [v1.0.3] Fix mất tiếng UDP 8.5Mbps trên điện thoại: thêm FFmpeg software audio decoder (MP2, AC3, EAC3, DTS, AAC-LATM)
    implementation("org.jellyfin.media3:media3-ffmpeg-decoder:1.3.1+2")

    // Networking & Image loading (lightweight)
    implementation("com.squareup.okhttp3:okhttp:4.12.0")
    implementation("io.coil-kt:coil:2.7.0")

    // Coroutines
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.8.1")
}
