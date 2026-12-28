import java.util.Properties

// P2P Screen 安卓 App 0.2.5 的移植（源：~/projects/p2p-screen/android @ 0.2.5，版本 code 7）。
// 作为 Android library 并进 Pixie APP：代码按原样拷贝（app/src/main/kotlin + core/src/main/kotlin 两个
// 源根，包名不动），只有入口（Pixie 桥）、资源改名（p2ps_ 前缀避开宿主工程）和品牌文案这几类改动。
plugins {
    id("com.android.library")
    id("org.jetbrains.kotlin.android")
}

// 自报版本（SessionController 的 hello 里 `android/<版本>`）：跟 Pixie APP 的版本号走（src-tauri/tauri.conf.json），
// 宿主日志靠它分辨装的是哪一版。
val pixieVersion = run {
    val conf = file("../../../tauri.conf.json")
    if (conf.exists()) {
        Regex("\"version\"\\s*:\\s*\"([^\"]+)\"").find(conf.readText())?.groupValues?.get(1)
    } else {
        null
    }
} ?: "0.0.0"

// 测试开关（原工程 -PallowScreenshots 的移植）：只对 debug 生效。控制界面默认设 FLAG_SECURE（RemoteActivity），
// 模拟器上联调要截图就得带着这个开关构建：./gradlew -PallowScreenshots=true :app:assembleDebug。
// release 不看这个开关，永远是 false。
val screenshotSwitch = providers.gradleProperty("allowScreenshots").orNull?.trim()?.lowercase()
if (screenshotSwitch != null && screenshotSwitch !in listOf("true", "false")) {
    throw GradleException("-PallowScreenshots 只能是 true 或 false，收到的是「$screenshotSwitch」")
}
val screenshotsAllowed = screenshotSwitch == "true"

android {
    namespace = "com.p2pscreen.app"
    compileSdk = 36

    defaultConfig {
        minSdk = 24
        buildConfigField("String", "VERSION_NAME", "\"$pixieVersion\"")
        // keep 规则真正随库走：没有这一行 consumer-rules.pro 就是死文件（首版移植时只写了
        // 文件没接线，release 实测 R8 照删 org.jni_zero → 连接必崩，见 4952464）。
        consumerProguardFiles("consumer-rules.pro")
    }

    buildTypes {
        debug {
            buildConfigField("boolean", "ALLOW_SCREENSHOTS", screenshotsAllowed.toString())
        }
        release {
            buildConfigField("boolean", "ALLOW_SCREENSHOTS", "false")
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
        viewBinding = true
        buildConfig = true
    }

    testOptions {
        unitTests.isReturnDefaultValues = true
        // 单元测试里核对「只有显式带了开关的 debug 构建才不设 FLAG_SECURE」（ScreenshotSwitchTest）。
        // 测试进程里的这个属性直接来自构建命令行上有没有 -PallowScreenshots=true，不经过上面算出来的值。
        unitTests.all { it.systemProperty("p2pscreen.allowScreenshots", screenshotsAllowed.toString()) }
    }

    sourceSets {
        getByName("main") {
            kotlin.srcDir("src/main/core/kotlin")
        }
        getByName("test") {
            kotlin.srcDir("src/test/core/kotlin")
        }
    }

    // 这个模块的 lint 不挡发布（宿主工程的 lintVital 只认 fatal，不受这里影响）。
    lint {
        checkReleaseBuilds = false
        abortOnError = false
    }
}

dependencies {
    implementation("androidx.core:core-ktx:1.13.1")
    implementation("androidx.appcompat:appcompat:1.7.1")
    implementation("com.google.android.material:material:1.12.0")
    implementation("androidx.lifecycle:lifecycle-runtime-ktx:2.6.2")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.9.0")
    implementation("io.github.webrtc-sdk:android:150.7871.10")
    implementation("com.squareup.okhttp3:okhttp:4.12.0")
    implementation("com.journeyapps:zxing-android-embedded:4.3.0")

    testImplementation("junit:junit:4.13.2")
    testImplementation("com.squareup.okhttp3:mockwebserver:4.12.0")
}

// 发布包 R8 的 keep 规则随库走（org.webrtc 的 JNI 回调、zxing 的 CaptureActivity）。
// okhttp / coroutines / zxing 在各自 AAR 里带 consumer rules，这里只补没有的。
