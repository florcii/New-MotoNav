plugins {
    id("com.android.application")
}

android {
    namespace = "com.motonav.tldemo"
    compileSdk = 35

    defaultConfig {
        applicationId = "com.motonav.tldemo"
        minSdk = 26
        targetSdk = 35
        versionCode = 1
        versionName = "1.0"
        ndk { abiFilters += setOf("arm64-v8a") }
    }

    buildTypes {
        getByName("release") {
            isMinifyEnabled = false
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
}

dependencies {
    // 腾讯导航 SDK 7.11.0：含骑行/步行红绿灯倒计时读秒回调
    implementation("com.tencent.map:tencent-map-nav-sdk-core:7.11.0")
    implementation("com.tencent.map:tencent-map-nav-sdk-tts:7.11.0")
    implementation("com.tencent.openmap:foundation:0.9.1.6875646-lite")
    implementation("androidx.appcompat:appcompat:1.7.0")
    implementation("androidx.constraintlayout:constraintlayout:2.2.0")
}

// 统一 kotlin-stdlib，避免腾讯 SDK 的旧 jdk7/jdk8 子包与新版重复类
configurations.all {
    resolutionStrategy {
        force("org.jetbrains.kotlin:kotlin-stdlib:1.8.22")
        force("org.jetbrains.kotlin:kotlin-stdlib-jdk7:1.8.22")
        force("org.jetbrains.kotlin:kotlin-stdlib-jdk8:1.8.22")
        eachDependency {
            if (requested.group == "org.jetbrains.kotlin" &&
                requested.name in setOf("kotlin-stdlib-jdk7", "kotlin-stdlib-jdk8")) {
                useVersion("1.8.22")
            }
        }
    }
}
