import java.util.Properties

plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.plugin.compose")
}

// 服务端地址不进仓库：写在 android/local.properties 的 kinetrail.origin（和 sdk.dir 同一个文件，git 忽略）。
val kinetrailOrigin: String = Properties()
    .apply { rootProject.file("local.properties").takeIf { it.exists() }?.inputStream()?.use { load(it) } }
    .getProperty("kinetrail.origin")?.trim()?.trimEnd('/')
    ?.takeIf { it.startsWith("https://") }
    ?: throw GradleException("android/local.properties 里要有 kinetrail.origin=https://<你的 Kinetrail 域名>")

android {
    namespace = "click.erikaalk.kinetrail.hc"
    compileSdk {
        version = release(37) { minorApiLevel = 0 }
    }

    defaultConfig {
        applicationId = "click.erikaalk.kinetrail.hc"
        // 只给本人手机（Android 16）用；34 起 HC 是系统模块，不用处理独立 HC App 的分支。
        minSdk = 34
        targetSdk = 36
        versionCode = 10
        versionName = "0.9.0"
        // 本人手机是 arm64；x86_64 留给模拟器验证识图。ML Kit 中文识别模型按 ABI 打包，不留其他架构。
        ndk { abiFilters += listOf("arm64-v8a", "x86_64") }
        buildConfigField("String", "KINETRAIL_ORIGIN", "\"$kinetrailOrigin\"")
    }

    buildFeatures {
        buildConfig = true
        compose = true
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    packaging {
        resources { excludes += "/META-INF/{AL2.0,LGPL2.1}" }
    }
}

dependencies {
    implementation("click.erikaalk.backup:sdk:0.1.0")
    // 界面只用设计库的组件和 token（全局 DESIGN.md 第 2 章），includeBuild 替换成本地模块
    implementation("click.erikaalk.coloroskit:kit")
    implementation("androidx.health.connect:connect-client:1.1.0")
    implementation("androidx.activity:activity-compose:1.13.0")
    implementation("androidx.lifecycle:lifecycle-runtime-ktx:2.9.4")

    implementation(platform("androidx.compose:compose-bom:2026.09.00"))
    implementation("androidx.compose.ui:ui")
    implementation("androidx.compose.foundation:foundation")

    // 报告识图：打包进 APK 的中文模型，离线运行，图片不出手机。
    implementation("com.google.mlkit:text-recognition-chinese:16.0.1")

    testImplementation("junit:junit:4.13.2")
    // 单测里解析日历响应用的 org.json 实现；Android 自带的那份在 JVM 单测里是会抛异常的桩。
    testImplementation("org.json:json:20240303")
    testImplementation("org.jetbrains.kotlin:kotlin-test-junit:2.4.20")
}
