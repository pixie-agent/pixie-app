package com.pixie.app

/**
 * 远程办公（P2P Screen 0.2.5 移植）要在进程一起来就初始化它的设置单例和通知渠道：
 * SessionManager 首次类加载就会读设置（配对冷却），通知渠道要在前台服务启动前建好。
 * Pixie 原来没有 Application 子类，这里补一个，只做转发，不碰 Tauri / wry 的启动流程。
 */
class PixieApplication : android.app.Application() {
  override fun onCreate() {
    super.onCreate()
    com.p2pscreen.app.App.init(this)
  }
}
