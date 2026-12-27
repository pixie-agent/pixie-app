package com.p2pscreen.app

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Test

/**
 * 控制界面的截屏保护（FLAG_SECURE）的默认值。
 *
 * `BuildConfig.ALLOW_SCREENSHOTS` 为 true 时 RemoteActivity 不设 FLAG_SECURE（android/app/build.gradle.kts）：
 * release 永远是 false；debug 只有在构建时显式带了 `-PallowScreenshots=true` 才是 true，那种包只用来在模拟器上截屏核对。
 * 这个类在 `./gradlew test` 跑到的每个构建类型上各跑一遍（debug 和 release 各 2 条）。
 */
class ScreenshotSwitchTest {
    /** 这次构建有没有带开关：Gradle 原样告诉测试进程的（testOptions），和 BuildConfig 里的值不是同一个来源。 */
    private val switchPassed: Boolean get() = System.getProperty("p2pscreen.allowScreenshots") == "true"

    @Test
    fun `只有显式带了开关的调试包才放开截屏`() {
        // 正常构建（./gradlew test，不带开关）：debug 和 release 都是 false。要是不带开关也放开了（默认值被改了），这里就不相等。
        // 带着开关：debug 是 true，release 还是 false（下一条在 release 上再说一遍，那一眼就能看懂）。
        assertEquals(switchPassed && BuildConfig.BUILD_TYPE == "debug", BuildConfig.ALLOW_SCREENSHOTS)
    }

    @Test
    fun `正式包不放开截屏`() {
        // 在 release 上跑：带着开关构建也一样是 false（release 不看 -PallowScreenshots）。
        if (BuildConfig.BUILD_TYPE == "debug") return
        assertFalse("正式包不设 FLAG_SECURE，系统截屏和录屏就能拍到远程画面", BuildConfig.ALLOW_SCREENSHOTS)
    }
}
