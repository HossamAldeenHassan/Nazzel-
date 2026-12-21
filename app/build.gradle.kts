plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.plugin.compose")
}

// -PnoFfmpeg builds the slim variant: no bundled ffmpeg, so no stream merging and no MP3 conversion.
val withFfmpeg = !project.hasProperty("noFfmpeg")

android {
    namespace = "com.hossamaldeenhassan.nazzel"
    compileSdk = 37
    compileSdkMinor = 2

    defaultConfig {
        applicationId = "com.hossamaldeenhassan.nazzel"
        minSdk = 24
        targetSdk = 36
        versionCode = 10
        versionName = if (withFfmpeg) "0.2.1" else "0.2.1-slim"
        buildConfigField("boolean", "HAS_FFMPEG", withFfmpeg.toString())
    }

    buildFeatures {
        compose = true
        buildConfig = true
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    // التوقيع: أسرار GitHub الأربعة موجودة -> مفتاح release ثابت من
    // البيئة (KEYSTORE_PATH). مش موجودة -> مفتاح debug مؤقت للتجربة.
    // عمر ما تحط keystore حقيقي في الريبو.
    signingConfigs {
        create("release") {
            storeFile = file(System.getenv("KEYSTORE_PATH") ?: "release.keystore")
            storePassword = System.getenv("KEYSTORE_PASSWORD")
            keyAlias = System.getenv("KEY_ALIAS")
            keyPassword = System.getenv("KEY_PASSWORD")
        }
    }

    buildTypes {
        release {
            // Trial builds are debug-signed and not yet device-proven.
            // Keep R8/resource shrinking off until startup and downloads are
            // verified on a real phone; the bundled native tools dominate
            // APK size, so shrinking saves little here.
            isMinifyEnabled = false
            isShrinkResources = false
            proguardFiles(
                getDefaultProguardFile("proguard-android-optimize.txt"),
                "proguard-rules.pro"
            )
            signingConfig = if (System.getenv("KEYSTORE_PASSWORD") != null) signingConfigs.getByName("release") else signingConfigs.getByName("debug")
        }
    }

    splits {
        abi {
            isEnable = true
            reset()
            include("arm64-v8a")
            isUniversalApk = false
        }
    }

    packaging {
        jniLibs {
            // yt-dlp/ffmpeg are executed from nativeLibraryDir, so native
            // libraries must be extracted to real files on disk.
            useLegacyPackaging = true
        }
        resources {
            excludes += setOf(
                "META-INF/DEPENDENCIES",
                "META-INF/*.kotlin_module"
            )
        }
    }
}

dependencies {
    testImplementation("junit:junit:4.13.2")
    implementation("androidx.core:core-ktx:1.20.0")
    implementation("androidx.activity:activity-compose:1.13.1")

    implementation(platform("androidx.compose:compose-bom:2026.12.00"))
    implementation("androidx.compose.ui:ui")
    implementation("androidx.compose.ui:ui-graphics")
    debugImplementation("androidx.compose.ui:ui-tooling-preview")
    implementation("androidx.compose.material3:material3")

    implementation("androidx.media3:media3-exoplayer:1.11.1")
    implementation("androidx.media3:media3-ui:1.11.1")
    // Local compression uses Android MediaCodec through Media3 Transformer:
    // the bundled yt-dlp FFmpeg build has no H.264/MPEG-4 encoder.
    implementation("androidx.media3:media3-transformer:1.11.1")
    implementation("androidx.media3:media3-effect:1.11.1")
    implementation("androidx.media3:media3-common:1.11.1")
    implementation("androidx.media3:media3-muxer:1.11.1")

    implementation("io.github.junkfood02.youtubedl-android:library:0.18.1")
    if (withFfmpeg) {
        implementation("io.github.junkfood02.youtubedl-android:ffmpeg:0.18.1")
    }
}
