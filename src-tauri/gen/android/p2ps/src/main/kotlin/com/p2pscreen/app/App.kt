package com.p2pscreen.app

import android.app.Application
import android.app.NotificationChannel
import android.app.NotificationManager
import android.content.Context
import android.os.Build
import com.p2pscreen.app.settings.AppSettings

/**
 * 移植改动（原工程这是一个 Application 子类，companion 里存 instance/settings）：
 * Pixie APP 有自己的 Application（PixieApplication），Android 只允许设一个，所以初始化收进
 * [init]，`App` 保留类名和 companion 的 `settings` / `instance` 入口，原有调用点不用改。
 * `instance` 的类型从 App 放宽成 Context：唯一的直接使用处（RemoteActivity 的剪贴板/Toast）只用 Context 方法。
 */
class App : Application() {
    override fun onCreate() {
        super.onCreate()
        init(this)
    }

    companion object {
        const val CHANNEL_ID = "remote_session"

        lateinit var instance: Context
            private set

        lateinit var settings: AppSettings
            private set

        /** 设置单例 + 通知渠道。宿主 Application 的 onCreate 里调（PixieApplication）；本 App 独立跑时走 onCreate。 */
        fun init(context: Context) {
            instance = context.applicationContext
            settings = AppSettings(instance)
            createNotificationChannel()
        }

        private fun createNotificationChannel() {
            if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return
            val channel = NotificationChannel(
                CHANNEL_ID,
                instance.getString(R.string.notification_channel_name),
                NotificationManager.IMPORTANCE_LOW,
            ).apply {
                description = instance.getString(R.string.notification_channel_description)
                setShowBadge(false)
            }
            instance.getSystemService(NotificationManager::class.java).createNotificationChannel(channel)
        }
    }
}

fun Context.dp(value: Float): Float = resources.displayMetrics.density * value
