package com.pixie.app

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.PowerManager
import android.provider.Settings
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.core.app.ServiceCompat
import org.json.JSONObject
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

/**
 * 故事 A：生成期间后台保活的前台服务（dataSync 类型）。
 *
 * 职责与口径（见 design spec §4 / 决策文档）：
 *  - 回复进行期间保住进程与 CPU：FGS 防 cached 冻结，PARTIAL_WAKE_LOCK 防锁屏后 SoC suspend。
 *  - 通知只在「不在前台」期间可见（前台时隐藏，回后台即现，回前台即收，结束/超时即清）。
 *    实现：服务随第一次生成启动并常驻到计数归零；前台期间 stopForeground(REMOVE) 收起通知，
 *    切后台时再 startForeground() 重新亮出——此时应用刚从可见状态转后台，属于系统文档列明的
 *    「从用户可见状态转换」豁免窗口，可合法重新提升（Android 12+ 后台启动限制不拦）。
 *  - 通知权限被拒（Android 13+）时系统自动不展示通知，服务与保活不受影响（A3 语义）。
 *  - 计数器支持多会话并发生成：start ++ / stop --，归零才真正收摊。
 *  - 双保险防泄漏：唤醒锁显式 30 分钟超时 + 看门狗「连续后台 30 分钟」自停（回前台即重置，
 *    避免打断前台正常长回复；时长依据 PO 决议 2026-12-28，debug 构建可经 Settings.Global
 *    临时调短供 QA 验证，release 固定）；两者触发或系统 dataSync 预算到点（onTimeout，API 35+）时，
 *    都先给前端发一次归位事件（__pixieOnGenerationStopped），再无条件收摊（通知不留残影）。
 *  - 用户从最近任务划掉应用 = 主动退出（onTaskRemoved）：同样发归位事件并收摊，不保活。
 *
 * 前端驱动：PixieBridge.startGenerationTracking(payload) / stopGenerationTracking()
 * （MainActivity.kt），服务不感知任何业务细节，只认「有几路生成在进行」。
 */
class GenerationForegroundService : Service() {

  companion object {
    const val ACTION_START = "com.pixie.app.action.GENERATION_START"
    const val ACTION_STOP = "com.pixie.app.action.GENERATION_STOP"
    const val ACTION_NOTIFICATION_STOP = "com.pixie.app.action.GENERATION_NOTIFICATION_STOP"

    private const val CHANNEL_ID = "generation"
    private const val NOTIFICATION_ID = 4202
    private const val WAKELOCK_TAG = "pixie:generation-keepalive"

    /**
     * 看门狗时长（release 固定值）：连续后台 30 分钟自停，回前台即取消重置。
     * 依据 PO 决议 2026-12-28（.orca/bots/po/stories/2026-12-28-story-a-watchdog-decision.md）：
     * 15 分钟会切掉常见的中长 agent 回合，30 分钟符合「看一眼手机」节奏。
     * 【QA 复核留档】数值 = 30 * 60 * 1000，位置 = 本 companion。
     */
    private const val WATCHDOG_BACKGROUND_MS = 30L * 60 * 1000
    /** 唤醒锁显式超时：与看门狗同段位（30 分钟），保证看门狗窗口内 CPU 不休眠；防泄漏双保险。 */
    private const val WAKELOCK_TIMEOUT_MS = 30L * 60 * 1000
    /** 通知「停止」按下后，等前端 stopGenerationTracking 的兜底窗口。 */
    private const val NOTIFICATION_STOP_FALLBACK_MS = 5L * 1000

    /** MainActivity onStart/onStop 写入；服务据此切换通知可见性与看门狗。 */
    @Volatile
    var isAppForeground: Boolean = true
      private set

    fun onMainActivityStarted() {
      isAppForeground = true
      instance?.handleAppForegrounded()
    }

    fun onMainActivityStopped() {
      isAppForeground = false
      instance?.handleAppBackgrounded()
    }

    /** 服务 → WebView 事件（归位/通知停止）经 MainActivity 持有的 WebView 转发。 */
    private var instance: GenerationForegroundService? = null

    /** 故事 R：当前是否有生成中的回合。直接读运行中服务实例的生成计数（companion 可读同类
     *  实例私有成员）——该计数即前端 begin/finish 的跟踪态（generationTracking → 本服务
     *  ACTION_START/STOP），不引入新的状态源。服务未运行（instance 为 null）视为无生成。 */
    val isGenerating: Boolean
      get() = (instance?.generations?.get() ?: 0) > 0
  }

  private val generations = AtomicInteger(0)
  private val timedOut = AtomicBoolean(false)
  private val mainHandler = Handler(Looper.getMainLooper())
  private var wakeLock: PowerManager.WakeLock? = null
  private var watchdogPending: Runnable? = null
  private var notifStopFallback: Runnable? = null

  /** 通知文案（由前端按当前语言传入；缺省给中文兜底）。 */
  private var notifChannelName: String = "回复进行中"
  private var notifTitle: String = "Pixie 正在工作"
  private var notifText: String = "正在回复你的消息…"
  private var notifStopLabel: String = "停止"

  /** 当前是否处于前台服务可见状态（startForeground 与 stopForeground 之间为 true）。 */
  private var notificationShowing = false

  override fun onCreate() {
    super.onCreate()
    instance = this
  }

  override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
    when (intent?.action) {
      ACTION_START -> {
        if (generations.incrementAndGet() == 1) timedOut.set(false) // 新一轮生成周期，预算超时状态清零
        applyPayload(intent)
        // startForegroundService 契约：必须尽快 startForeground；若此刻应用在前台，
        // 立即收起通知（前台不展示，A3 口径），等真正切后台时再亮出。
        showNotification()
        if (isAppForeground) hideNotification()
        acquireWakeLock()
        if (!isAppForeground) armWatchdog()
      }
      ACTION_STOP -> {
        if (generations.decrementAndGet() <= 0) {
          generations.set(0)
          shutdown()
        }
      }
      ACTION_NOTIFICATION_STOP -> {
        // 用户点了通知上的「停止」：真正的停止逻辑在前端（stopGeneration），这里只递事件。
        dispatchToWebView("__pixieOnNotificationStop && __pixieOnNotificationStop()")
        // 兜底：前端没接住（WebView 已死等）就按超时口径收摊，避免通知里的「停止」失灵。
        cancelNotifStopFallback()
        notifStopFallback = Runnable {
          notifStopFallback = null
          if (generations.get() > 0) {
            dispatchGenerationStopped("timeout")
            shutdown()
          }
        }
        mainHandler.postDelayed(notifStopFallback!!, NOTIFICATION_STOP_FALLBACK_MS)
      }
      else -> {
        // 重启等异常路径的空 intent：直接收摊（我们用 START_NOT_STICKY，正常不该发生）。
        if (generations.get() <= 0) shutdown()
      }
    }
    return START_NOT_STICKY
  }

  override fun onDestroy() {
    cancelWatchdog()
    cancelNotifStopFallback()
    releaseWakeLock()
    notificationShowing = false
    NotificationManagerCompat.from(this).cancel(NOTIFICATION_ID)
    instance = null
    super.onDestroy()
  }

  override fun onTaskRemoved(rootIntent: Intent?) {
    // 从最近任务划掉 = 用户主动退出：不保活（PO 口径）。若 WebView 还活着会收到归位事件。
    if (generations.get() > 0) {
      dispatchGenerationStopped("task-removed")
      shutdown()
    }
    super.onTaskRemoved(rootIntent)
  }

  override fun onBind(intent: Intent?): IBinder? = null

  // ---- 前后台切换（MainActivity onStart/onStop 调进来） ----

  private fun handleAppBackgrounded() {
    if (generations.get() <= 0) return
    showNotification()
    armWatchdog()
  }

  private fun handleAppForegrounded() {
    if (generations.get() <= 0) return
    cancelWatchdog()
    hideNotification()
  }

  // ---- 通知可见性 ----

  /** 契约要求尽快 startForeground；之后按前台状态决定立即收起还是保持展示。 */
  private fun showNotification() {
    ensureChannel()
    val notification = buildNotification()
    notificationShowing = true
    try {
      ServiceCompat.startForeground(
        this, NOTIFICATION_ID, notification,
        ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC,
      )
    } catch (e: Exception) {
      // 理论上只可能发生在豁免窗口之外的后台重提升（罕见时序）；服务退化为普通后台服务继续运行。
      android.util.Log.w("GenerationFGS", "startForeground failed: ${e.message}")
    }
  }

  private fun hideNotification() {
    notificationShowing = false
    ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE)
  }

  private fun updateNotificationText() {
    if (!notificationShowing) return
    // 厂商 ROM 通知异常不拖垮前台服务：降级与 startForeground 失败同一条路——
    // 服务照常跑，这一条通知放弃；不重试、不提示用户。
    try {
      NotificationManagerCompat.from(this).notify(NOTIFICATION_ID, buildNotification())
    } catch (e: Exception) {
      android.util.Log.w("GenerationFGS", "notify failed: ${e.javaClass.simpleName}: ${e.message}")
    }
  }

  private fun buildNotification(): Notification {
    val stopIntent = PendingIntent.getService(
      this, 0,
      Intent(this, GenerationForegroundService::class.java).setAction(ACTION_NOTIFICATION_STOP),
      PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
    )
    val contentIntent = PendingIntent.getActivity(
      this, 0,
      Intent(this, MainActivity::class.java),
      PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
    )
    return NotificationCompat.Builder(this, CHANNEL_ID)
      .setSmallIcon(R.drawable.ic_stat_pixie)
      .setContentTitle(notifTitle)
      .setContentText(notifText)
      .setOngoing(true)
      .setOnlyAlertOnce(true)
      .setShowWhen(false)
      .setContentIntent(contentIntent)
      .addAction(0, notifStopLabel, stopIntent)
      .setCategory(NotificationCompat.CATEGORY_PROGRESS)
      .setPriority(NotificationCompat.PRIORITY_LOW)
      .build()
  }

  /** API 26+ 必须先建渠道再发通知；IMPORTANCE_LOW：静默、无横幅、无声音（spec §4）。
   *  渠道创建后名字不可再由系统改，但 name/description 允许应用重设——每次确保
   *  渠道时用当前语言文案再设一遍，否则首次创建时的语言被永久固定（spec v1.2）。 */
  private fun ensureChannel() {
    if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return
    val nm = getSystemService(NotificationManager::class.java) ?: return
    val existing = nm.getNotificationChannel(CHANNEL_ID)
    if (existing != null) {
      if (existing.name?.toString() != notifChannelName) {
        existing.name = notifChannelName
        nm.createNotificationChannel(existing)
      }
      return
    }
    val channel = NotificationChannel(CHANNEL_ID, notifChannelName, NotificationManager.IMPORTANCE_LOW)
    channel.setShowBadge(false)
    nm.createNotificationChannel(channel)
  }

  private fun applyPayload(intent: Intent) {
    val raw = intent.getStringExtra("payload") ?: return
    try {
      val json = JSONObject(raw)
      notifChannelName = json.optString("channelName", notifChannelName)
      notifTitle = json.optString("title", notifTitle)
      notifText = json.optString("text", notifText)
      notifStopLabel = json.optString("stopLabel", notifStopLabel)
      updateNotificationText()
    } catch (ignored: Exception) {
    }
  }

  // ---- 唤醒锁 ----

  private fun acquireWakeLock() {
    if (wakeLock == null) {
      val pm = getSystemService(Context.POWER_SERVICE) as? PowerManager ?: return
      wakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, WAKELOCK_TAG).apply {
        setReferenceCounted(false)
      }
    }
    if (wakeLock?.isHeld != true) {
      try {
        wakeLock?.acquire(WAKELOCK_TIMEOUT_MS)
      } catch (e: Exception) {
        android.util.Log.w("GenerationFGS", "acquire wakelock failed: ${e.message}")
      }
    }
  }

  private fun releaseWakeLock() {
    try {
      if (wakeLock?.isHeld == true) wakeLock?.release()
    } catch (ignored: Exception) {
    }
  }

  // ---- 看门狗（连续后台 15 分钟自停，回前台取消） ----

  private fun armWatchdog() {
    cancelWatchdog()
    val task = Runnable {
      watchdogPending = null
      if (generations.get() <= 0 || isAppForeground) return@Runnable
      dispatchGenerationStopped("timeout")
      shutdown()
    }
    watchdogPending = task
    // 每次转后台启动看门狗时读一次时长：debug 构建 QA 在发起生成前 put 即生效
    mainHandler.postDelayed(task, watchdogMillis())
  }

  /**
   * 看门狗当前时长。release 构建固定 30 分钟（不含任何读取路径，代码走查可确认）。
   * debug 构建（BuildConfig.DEBUG）可经 Settings.Global 临时调短，供 QA 验证触发链路：
   *   adb shell settings put global pixie_debug_watchdog_millis 120000   （调短为 2 分钟）
   *   adb shell settings delete global pixie_debug_watchdog_millis       （恢复默认 30 分钟）
   * key 未设置 = 30 分钟；override 只改时长——回前台计时重置与触发行为（有正文→已中断、
   * 无正文→红色错误块、通知消失、不标完成）完全不变。
   */
  private fun watchdogMillis(): Long {
    if (!BuildConfig.DEBUG) return WATCHDOG_BACKGROUND_MS
    return try {
      Settings.Global.getLong(contentResolver, "pixie_debug_watchdog_millis", WATCHDOG_BACKGROUND_MS)
    } catch (e: Exception) {
      WATCHDOG_BACKGROUND_MS
    }
  }

  private fun cancelWatchdog() {
    watchdogPending?.let { mainHandler.removeCallbacks(it) }
    watchdogPending = null
  }

  private fun cancelNotifStopFallback() {
    notifStopFallback?.let { mainHandler.removeCallbacks(it) }
    notifStopFallback = null
  }

  // ---- 系统 dataSync 预算到点（API 35+：onTimeout） ----

  /** Android 16 (API 36) 双参签名；dataSync 无子类型，参数不参与逻辑。 */
  override fun onTimeout(startId: Int, fgsSubType: Int) {
    handleSystemTimeout()
  }

  /** Android 15 (API 35) 单参签名（API 36 起标记废弃，但仍是实际回调入口）。 */
  override fun onTimeout(fgsType: Int) {
    handleSystemTimeout()
  }

  private fun handleSystemTimeout() {
    if (!timedOut.compareAndSet(false, true)) return
    dispatchGenerationStopped("budget")
    shutdown()
  }

  // ---- 收摊（唯一出口，保证无通知残影） ----

  private fun shutdown() {
    cancelWatchdog()
    cancelNotifStopFallback()
    releaseWakeLock()
    generations.set(0)
    notificationShowing = false
    ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE)
    NotificationManagerCompat.from(this).cancel(NOTIFICATION_ID)
    stopSelf()
  }

  // ---- 服务 → WebView 事件 ----

  /** 归位事件：前端把仍在生成的会话按「有正文→已中断 / 无正文→失败」收口（spec §4.2）。 */
  private fun dispatchGenerationStopped(reason: String) {
    val safeReason = reason.replace(Regex("[^a-z-]"), "")
    dispatchToWebView(
      "(function(){ try { if (typeof window.__pixieOnGenerationStopped === 'function') { " +
        "window.__pixieOnGenerationStopped({reason:'$safeReason'}); return 'handled'; } } catch (e) {} " +
        "return 'missing'; })()",
    )
  }

  private fun dispatchToWebView(js: String) {
    mainHandler.post {
      MainActivity.dispatchToWebView(js)
    }
  }
}
