plugins {
    // AGP 9 起内置 Kotlin 支持，不再应用 org.jetbrains.kotlin.android（同 app 模块）
    id("com.android.library")
}

android {
    namespace = "com.example.liquidglass"
    // 与 LiquidVivo app 对齐（原开源库 compileSdk=36）
    compileSdk = 37

    defaultConfig {
        // 库 minSdk 可低于 app（app=28）；AGSL 透镜 2.0 路径运行时要求 API 33+
        minSdk = 24
        consumerProguardFiles("consumer-rules.pro")
    }

    // 原开源库的 C++/NDK CPU 管线（src/main/cpp + CMake）已移除：
    // 本机未安装 NDK/CMake，且 LiquidVivo 目标设备（OriginOS 5/6 = Android 15/16，
    // API 35/36）全部走 API 33+ 的 AGSL 透镜路径，不使用 native fallback。

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
}

dependencies {
    implementation("androidx.core:core-ktx:1.13.1")

    // 以下仅个别控件用到，compileOnly：不强制使用方引入（同原开源库设计）
    compileOnly("androidx.appcompat:appcompat:1.7.0")
    compileOnly("com.google.android.material:material:1.12.0")
    compileOnly("androidx.viewpager2:viewpager2:1.1.0")
}
