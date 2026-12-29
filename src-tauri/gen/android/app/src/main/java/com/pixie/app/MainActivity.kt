package com.pixie.app

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import android.view.View
import android.view.ViewTreeObserver
import android.view.WindowManager
import android.webkit.JavascriptInterface
import android.webkit.WebView
import androidx.activity.OnBackPressedCallback
import androidx.activity.enableEdgeToEdge
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsAnimationCompat
import androidx.core.view.ViewCompat
import org.json.JSONObject
import java.io.File

/**
 * 远程办公（控制端）需要的两件原生能力，都以 @JavascriptInterface 暴露给 WebView（对象名 PixieAndroid）：
 *
 *  1. 剪贴板与「取文件」落盘（/remote-view/bridge.js 在内嵌 /view 页面里转发调用，桥形状与桌面端
 *     Electron preload 一致——__p2psDesktopClipboard / window.p2psd）：
 *       · readClipboard / writeClipboard：只在用户点「粘贴到电脑」等手势里由页面发起；Android 10+
 *         要求应用在前台才有剪贴板读权限，正好满足。
 *       · saveFileBegin/Chunk/End/Fail：文件按 6000 字节一块从页面传来（base64），写到本应用自己的
 *         外部目录 RemoteOffice/（Android/data/<pkg>/files/RemoteOffice，无需任何系统权限）。
 *         临时文件 .part、完成改名、重名不覆盖、失败清理，对齐 p2p-screen filex-host 的落盘规则。
 *       · downloadsPath：给页面展示保存目录。
 *  2. 全屏：enterImmersive / exitImmersive——Android WebView 的 HTML5 requestFullscreen 被 wry 压掉
 *     （RustWebChromeClient.onShowCustomView 立即 onCustomViewHidden），远程画面全屏走沉浸式（隐藏系统栏）。
 *
 * 返回键：在 onWebViewCreate 里注册自己的 OnBackPressedCallback——注册晚于 wry 的（wry 在 setWebView
 * 里注册），同一次派发里 dispatcher 只调最后注册的那个。先问网页（window.__pixieRemoteBackHook，
 * 远程办公覆盖层挂的）：返回 true 表示已处理（先退全屏、再关远程层）；没处理才按 wry 的默认行为
 * （能后退就后退；不能后退时，生成中回桌面保活（故事 R），否则退出 Activity）。
 */
class MainActivity : TauriActivity() {
  companion object {
    private const val NOTIF_PERMISSION_REQUEST_CODE = 4201

    /** 故事 A：服务 → WebView 的事件通道。GenerationForegroundService 需要把
     *  归位/通知停止事件递给前端时经这里 evaluateJavascript（调用方须已在主线程，
     *  服务侧已先经 mainHandler.post）。WebView 销毁后置 null，事件自然丢弃。 */
    @Volatile
    private var currentWebView: WebView? = null

    fun dispatchToWebView(js: String) {
      currentWebView?.evaluateJavascript(js, null)
    }
  }

  private var webView: WebView? = null
  private var backCallback: OnBackPressedCallback? = null

  override fun onCreate(savedInstanceState: Bundle?) {
    enableEdgeToEdge()
    super.onCreate(savedInstanceState)

    // When enableEdgeToEdge() is active (especially on Android 15+ / API 35),
    // the system forces adjustNothing behaviour, meaning the soft keyboard
    // overlays the WebView without resizing it. The visualViewport API in
    // WebView is unreliable, so we detect keyboard visibility at the native
    // level and inject the keyboard height as bottom padding on the WebView
    // so the HTML content scrolls up above the keyboard.
    val rootView = window.decorView.findViewById<View>(android.R.id.content)
    rootView.viewTreeObserver.addOnGlobalLayoutListener(object : ViewTreeObserver.OnGlobalLayoutListener {
      override fun onGlobalLayout() {
        val insets = ViewCompat.getRootWindowInsets(rootView)
        if (insets != null) {
          val imeVisible = insets.isVisible(WindowInsetsCompat.Type.ime())
          val imeHeight = if (imeVisible) insets.getInsets(WindowInsetsCompat.Type.ime()).bottom else 0
          val navHeight = insets.getInsets(WindowInsetsCompat.Type.systemBars()).bottom
          // When IME is visible, we need to pad the WebView by the IME height
          // minus the navigation bar height (since edge-to-edge already accounts
          // for the nav bar). When IME is hidden, clear the extra padding.
          val extraBottom = if (imeVisible) imeHeight - navHeight else 0
          webView?.setPadding(0, 0, 0, Math.max(0, extraBottom))
        }
      }
    })
  }

  override fun onWebViewCreate(webView: WebView) {
    this.webView = webView
    currentWebView = webView
    webView.addJavascriptInterface(PixieBridge(this), "PixieAndroid")
    installBackHandler()
  }

  override fun onStart() {
    super.onStart()
    GenerationForegroundService.onMainActivityStarted()
  }

  override fun onStop() {
    super.onStop()
    GenerationForegroundService.onMainActivityStopped()
  }

  override fun onDestroy() {
    currentWebView = null
    super.onDestroy()
  }

  override fun onResume() {
    super.onResume()
    clearScreenshotBlock()
  }

  override fun onWindowFocusChanged(hasFocus: Boolean) {
    super.onWindowFocusChanged(hasFocus)
    if (hasFocus) clearScreenshotBlock()
  }

  /**
   * 主人真机反馈：手机上截屏提示「安全限制不允许截屏」。我们全栈（应用源码、生成 Kotlin、合并清单、
   * wry/tao/tauri 依赖）从未设置 FLAG_SECURE，AOSP 模拟器（含远程视频播放时）也复现不了该拦截，
   * 判断是个别 ROM 的策略（隐私保护/安全视频）给窗口加的 FLAG_SECURE。这里在恢复与重新获得焦点时
   * 兜底清掉，保证用户随时能截屏。clearFlags 只动 FLAG_SECURE 一个标志位，不影响沉浸式系统栏、
   * 返回键、剪贴板桥等既有行为。
   */
  private fun clearScreenshotBlock() {
    window.clearFlags(WindowManager.LayoutParams.FLAG_SECURE)
  }

  /** 注册应用级返回键处理（见类注释）。wry 的回调已由 setWebView 注册，这里晚于它，优先级更高。 */
  private fun installBackHandler() {
    backCallback?.let { it.isEnabled = false; it.remove() }
    val callback = object : OnBackPressedCallback(true) {
      override fun handleOnBackPressed() {
        val w = webView
        if (w == null) {
          // WebView 未建成的退化路径（极罕见）：维持原样退出——故事 R 的生成中保活不覆盖此分支。
          finish()
          return
        }
        w.evaluateJavascript(
          "(function(){ try { if (typeof window.__pixieRemoteBackHook === 'function' && window.__pixieRemoteBackHook()) return 'handled'; } catch (e) {} return 'default'; })()"
        ) { result ->
          if (result != null && result.contains("handled")) return@evaluateJavascript
          // 默认行为（与 wry 的 WryActivity 相同）：能后退就后退。
          runOnUiThread {
            if (w.canGoBack()) {
              w.goBack()
            } else if (GenerationForegroundService.isGenerating) {
              // 故事 R：生成中回桌面而不退出——与 HOME 同落点（onStop 不 finish，进程存活、
              // 回复续流）；onStop → 服务 onMainActivityStopped 会自动重挂通知并启动看门狗。
              moveTaskToBack(true)
            } else {
              finish()
            }
          }
        }
      }
    }
    onBackPressedDispatcher.addCallback(this, callback)
    backCallback = callback
  }

  private fun immersiveController(): androidx.core.view.WindowInsetsControllerCompat? =
    WindowCompat.getInsetsController(window, window.decorView)

  /** 远程办公桥：只服务于内嵌 /view 页面（bridge.js）。没有列目录、没有任意路径写——落盘只在固定目录。 */
  class PixieBridge(private val activity: MainActivity) {
    private val saves = java.util.concurrent.ConcurrentHashMap<String, SaveState>()
    private val mainHandler = android.os.Handler(android.os.Looper.getMainLooper())

    private class SaveState(val dir: File, val tmp: File, var received: Long, var finalName: String)

    // ---- 剪贴板（文字，只在用户手势里被页面调用） ----

    @JavascriptInterface
    fun readClipboard(): String {
      val cm = activity.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager ?: return ""
      val clip = cm.primaryClip ?: return ""
      return if (clip.itemCount > 0) clip.getItemAt(0).coerceToText(activity)?.toString() ?: "" else ""
    }

    @JavascriptInterface
    fun writeClipboard(text: String) {
      val cm = activity.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager ?: return
      cm.setPrimaryClip(ClipData.newPlainText("Pixie", text))
    }

    // ---- 取文件落盘 ----

    /** 保存目录：应用专属外部存储（无需权限，用户可经文件管理器/USB 访问）；不可用时退应用内部目录。 */
    private fun officeDir(): File {
      val ext = activity.getExternalFilesDir(null)
      val base = ext ?: activity.filesDir
      return File(base, "RemoteOffice").also { it.mkdirs() }
    }

    /** 文件名消毒：去路径分隔符与控制字符，限长，保证非空（对齐 filex-host 的保守做法）。 */
    private fun sanitizeName(raw: String): String {
      var name = raw.replace(Regex("[\\\\/:*?\"<>|\\x00-\\x1f]"), "_").trim().trimStart('.')
      if (name.length > 120) {
        val dot = name.lastIndexOf('.')
        name = if (dot > 0 && name.length - dot <= 8) name.take(120 - (name.length - dot)) + name.substring(dot) else name.take(120)
      }
      if (name.isEmpty() || name == "." || name == "..") name = "file"
      return name
    }

    /** 重名不覆盖：存在就追加 " (n)"。 */
    private fun dedupe(dir: File, name: String): String {
      if (!File(dir, name).exists()) return name
      val dot = name.lastIndexOf('.')
      val stem = if (dot > 0) name.substring(0, dot) else name
      val ext = if (dot > 0) name.substring(dot) else ""
      var n = 1
      while (File(dir, "$stem ($n)$ext").exists()) n++
      return "$stem ($n)$ext"
    }

    @JavascriptInterface
    fun saveFileBegin(id: String, name: String, size: Long): String {
      return try {
        // id 是页面为一次传输生成的 8 位十六进制串（view.js randomFileId）；进文件名前先过格式。
        if (!Regex("^[0-9a-f]{4,32}$").matches(id) || size < 0 || size > 2L * 1024 * 1024 * 1024) {
          JSONObject().put("ok", false).put("code", if (size > 2L * 1024 * 1024 * 1024) "too-large" else "io").toString()
        } else {
          val dir = officeDir()
          val safe = sanitizeName(name)
          val finalName = dedupe(dir, safe)
          val tmp = File(dir, ".$safe.p2ps-$id.part")
          tmp.delete()
          saves[id] = SaveState(dir, tmp, 0L, finalName)
          JSONObject().put("ok", true).put("name", safe).toString()
        }
      } catch (e: Exception) {
        JSONObject().put("ok", false).put("code", "io").toString()
      }
    }

    @JavascriptInterface
    fun saveFileChunk(id: String, base64: String): String {
      val state = saves[id] ?: return JSONObject().put("ok", false).put("code", "io").toString()
      return try {
        val bytes = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
          java.util.Base64.getDecoder().decode(base64)
        } else {
          android.util.Base64.decode(base64, android.util.Base64.DEFAULT)
        }
        java.io.FileOutputStream(state.tmp, true).use { it.write(bytes) }
        state.received += bytes.size
        JSONObject().put("ok", true).put("received", state.received).toString()
      } catch (e: Exception) {
        state.tmp.delete()
        saves.remove(id)
        JSONObject().put("ok", false).put("code", "io").toString()
      }
    }

    @JavascriptInterface
    fun saveFileEnd(id: String): String {
      val state = saves.remove(id) ?: return JSONObject().put("ok", false).toString()
      return try {
        val final = File(state.dir, state.finalName)
        if (state.tmp.renameTo(final)) {
          JSONObject().put("ok", true).put("name", state.finalName).toString()
        } else {
          state.tmp.delete()
          JSONObject().put("ok", false).put("code", "io").toString()
        }
      } catch (e: Exception) {
        state.tmp.delete()
        JSONObject().put("ok", false).put("code", "io").toString()
      }
    }

    @JavascriptInterface
    fun saveFileFail(id: String, reason: String): String {
      saves.remove(id)?.tmp?.delete()
      return JSONObject().put("ok", true).toString()
    }

    @JavascriptInterface
    fun downloadsPath(): String = officeDir().absolutePath

    // ---- 扫码：相机权限被拒后的「去设置」入口（WebView 的 getUserMedia 权限走 wry 的 onPermissionRequest） ----

    @JavascriptInterface
    fun openAppSettings() {
      mainHandler.post {
        try {
          val intent = android.content.Intent(android.provider.Settings.ACTION_APPLICATION_DETAILS_SETTINGS)
          intent.data = android.net.Uri.fromParts("package", activity.packageName, null)
          intent.addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK)
          activity.startActivity(intent)
        } catch (e: Exception) {
          // 个别 ROM 没有这个面板：退回应用信息页，再不行就静默放弃（用户仍可手动去设置）。
          try {
            activity.startActivity(android.content.Intent(android.provider.Settings.ACTION_APPLICATION_SETTINGS))
          } catch (ignored: Exception) {}
        }
      }
    }

    // ---- 全屏（沉浸式） ----

    @JavascriptInterface
    fun enterImmersive() {
      mainHandler.post {
        val controller = activity.immersiveController() ?: return@post
        controller.systemBarsBehavior =
          androidx.core.view.WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
        controller.hide(WindowInsetsCompat.Type.systemBars())
      }
    }

    @JavascriptInterface
    fun exitImmersive() {
      mainHandler.post {
        activity.immersiveController()?.show(WindowInsetsCompat.Type.systemBars())
      }
    }

    // ---- 故事 A：生成期间后台保活（GenerationForegroundService）+ 通知权限 ----
    //
    // startGenerationTracking 由前端在发起回复时调用（此时应用必在前台，满足 FGS 后台启动限制）；
    // stopGenerationTracking 在回复结束（done/error/手动停止）时调用。服务内部按计数器支持并发生成。
    // payload 为 JSON：{ channelName, title, text, stopLabel }——文案由前端按当前 i18n 语言给出，
    // 服务在缺省时用中文兜底。

    @JavascriptInterface
    fun startGenerationTracking(payload: String) {
      val intent = Intent(activity, GenerationForegroundService::class.java)
        .setAction(GenerationForegroundService.ACTION_START)
      intent.putExtra("payload", payload)
      androidx.core.content.ContextCompat.startForegroundService(activity, intent)
    }

    @JavascriptInterface
    fun stopGenerationTracking() {
      try {
        // 保活服务运行期间应用不属于后台状态，startService 不会触发后台限制；
        // 时序缝隙里失败也无妨（看门狗/预算兜底会收摊），静默即可。
        activity.startService(
          Intent(activity, GenerationForegroundService::class.java)
            .setAction(GenerationForegroundService.ACTION_STOP),
        )
      } catch (ignored: Exception) {
      }
    }

    /** Android 13+ 首次发起回复时请求通知权限（系统弹窗，无自定义前置说明层）。 */
    @JavascriptInterface
    fun requestNotificationPermission() {
      mainHandler.post {
        if (Build.VERSION.SDK_INT >= 33) {
          androidx.core.app.ActivityCompat.requestPermissions(
            activity,
            arrayOf(android.Manifest.permission.POST_NOTIFICATIONS),
            NOTIF_PERMISSION_REQUEST_CODE,
          )
        }
        // < 13 无此运行时权限：无需请求（通知开关在系统设置里，isNotificationPermissionGranted 已覆盖）。
      }
    }

    /** 通知权限是否已授权（Android 13+ 查运行时权限；更低版本查系统通知开关）。 */
    @JavascriptInterface
    fun isNotificationPermissionGranted(): Boolean {
      return if (Build.VERSION.SDK_INT >= 33) {
        androidx.core.content.ContextCompat.checkSelfPermission(
          activity, android.Manifest.permission.POST_NOTIFICATIONS,
        ) == PackageManager.PERMISSION_GRANTED
      } else {
        androidx.core.app.NotificationManagerCompat.from(activity).areNotificationsEnabled()
      }
    }

    /** 「生成期间的通知」设置行被拒后的入口：跳系统应用通知设置页。 */
    @JavascriptInterface
    fun openNotificationSettings() {
      mainHandler.post {
        try {
          val intent = if (Build.VERSION.SDK_INT >= 26) {
            Intent(android.provider.Settings.ACTION_APP_NOTIFICATION_SETTINGS)
              .putExtra(android.provider.Settings.EXTRA_APP_PACKAGE, activity.packageName)
          } else {
            Intent(android.provider.Settings.ACTION_APPLICATION_DETAILS_SETTINGS)
              .setData(android.net.Uri.fromParts("package", activity.packageName, null))
          }
          intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
          activity.startActivity(intent)
        } catch (e: Exception) {
          // 个别 ROM 没有通知面板：退回应用信息页（与 openAppSettings 同款兜底），再不行静默放弃。
          try {
            activity.startActivity(Intent(android.provider.Settings.ACTION_APPLICATION_SETTINGS))
          } catch (ignored: Exception) {}
        }
      }
    }

    // ---- 远程办公（P2P Screen 移植） ----

    /**
     * 顶栏「远程办公」按钮的原生入口：打开 P2P Screen 的连接页（原生相机扫码、粘贴配对地址、
     * 最近连接）。连接结束（断开/关闭）后连接页自动 finish 回到这里（见 p2ps MainActivity 的
     * EXTRA_FROM_PIXIE）。Android 上不再走网页版远程办公。
     */
    @JavascriptInterface
    fun startRemoteOffice() {
      mainHandler.post {
        try {
          val intent = android.content.Intent(activity, com.p2pscreen.app.ui.MainActivity::class.java)
          intent.putExtra(com.p2pscreen.app.ui.MainActivity.EXTRA_FROM_PIXIE, true)
          activity.startActivity(intent)
        } catch (ignored: Exception) {
          // p2ps 模块缺失这类构建错误不该把 WebView 桥弄坏：静默放弃。
        }
      }
    }
  }
}
