// Aliyun mirrors are listed first so dependency & plugin resolution is fast
// from mainland China; google()/mavenCentral() remain as fallbacks.
buildscript {
    repositories {
        maven("https://maven.aliyun.com/repository/google")
        maven("https://maven.aliyun.com/repository/central")
        maven("https://maven.aliyun.com/repository/gradle-plugin")
        maven("https://maven.aliyun.com/repository/public")
        google()
        mavenCentral()
    }
    dependencies {
        classpath("com.android.tools.build:gradle:8.11.0")
        // KGP 2.0.21：p2ps 模块（P2P Screen 0.2.5 移植）的代码是 Kotlin 2.0 写的，
        // 两处只在 K2 下编译通过（自引用属性初始化、ViewParent 重载解析）；KGP 1.9.25 编不过。
        classpath("org.jetbrains.kotlin:kotlin-gradle-plugin:2.0.21")
    }
}

allprojects {
    repositories {
        maven("https://maven.aliyun.com/repository/google")
        maven("https://maven.aliyun.com/repository/central")
        maven("https://maven.aliyun.com/repository/gradle-plugin")
        maven("https://maven.aliyun.com/repository/public")
        google()
        mavenCentral()
    }
}

tasks.register("clean").configure {
    delete("build")
}
