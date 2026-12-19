import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
    id("org.jetbrains.kotlin.plugin.compose")
}

android {
    namespace = "top.ieop.clipbridge"
    compileSdk = 35

    defaultConfig {
        applicationId = "top.ieop.clipbridge"
        minSdk = 26
        targetSdk = 35
        versionCode = 1
        versionName = "0.1.0"

        // 预置电脑端 EndpointId（逗号分隔，可多台）：装完即配对，不用手抄 hex。
        // 可用 -Pclipbridge.peers=<id,id> 覆盖（打包给别人时留空）。
        // 构建戳：CI 传 CLIPBRIDGE_BUILD（时间-短 sha），本地构建用当前时间兜底；设置弹窗底部显示，便于核对装的哪一版
        val stamp = System.getenv("CLIPBRIDGE_BUILD")
            ?: SimpleDateFormat("yyyyMMdd-HHmm", Locale.US).format(Date())
        buildConfigField("String", "BUILD_STAMP", "\"$stamp\"")
        buildConfigField(
            "String",
            "DEFAULT_PEERS",
            "\"${project.findProperty("clipbridge.peers") ?: "6304b32c30c7506ede97bfb4378dabb8fa0ce388b46508636256d76ca4ab9c6e,47127edd3a351b5dd3d922fce9cd7a2d3c86620cb6eb0b35f1805f2c88b7751c"}\""
        )
    }

    // CI 和本机共用同一把 debug key（android/keystore/debug.keystore）：
    // 换机器出的 APK 也能直接 install -r 覆盖安装，不用先卸载丢历史
    signingConfigs {
        create("shared") {
            storeFile = rootProject.file("keystore/debug.keystore")
            storePassword = "android"
            keyAlias = "androiddebugkey"
            keyPassword = "android"
        }
    }

    buildTypes {
        getByName("debug") { signingConfig = signingConfigs.getByName("shared") }
        getByName("release") { signingConfig = signingConfigs.getByName("shared") }
    }

    buildFeatures {
        compose = true
        buildConfig = true
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    kotlinOptions {
        jvmTarget = "17"
    }
}

dependencies {
    implementation("androidx.core:core-ktx:1.13.1")
    implementation("androidx.activity:activity-compose:1.9.2")
    implementation(platform("androidx.compose:compose-bom:2024.09.03"))
    implementation("androidx.compose.ui:ui")
    implementation("androidx.compose.material3:material3")
    implementation("androidx.work:work-runtime-ktx:2.9.1")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.8.1")
}
