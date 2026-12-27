package com.p2pscreen.app.debug

import android.content.Context
import com.p2pscreen.app.session.SessionManager

/**
 * release 构建不包含本地回环测试：这个占位实现让正式包里没有调试用的宿主代码。
 * debug 构建使用 `src/debug` 下同名的实现。
 */
object LoopbackHost {
    fun isAvailable(): Boolean = false

    /** 入口在发布包里不显示，这个函数不会被调用到；返回值和调试构建的类型保持一致。 */
    @Suppress("UNUSED_PARAMETER")
    fun connect(context: Context, withToken: Boolean): SessionManager.Refused? = SessionManager.Refused.Busy
}
