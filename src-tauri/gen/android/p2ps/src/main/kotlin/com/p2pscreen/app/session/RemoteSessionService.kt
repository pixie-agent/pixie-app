package com.p2pscreen.app.session

import android.app.Notification
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import android.util.Log
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import com.p2pscreen.app.App
import com.p2pscreen.app.R
import com.p2pscreen.core.protocol.SessionPhase
import com.p2pscreen.core.protocol.SessionState
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.launch

/**
 * 前台服务：会话期间让进程在后台存活，并在通知栏显示状态和「断开」按钮。
 *
 * 类型是 specialUse。按用途本该是 connectedDevice（通过网络操作外部设备），但 Android 14+ 要求
 * 这个类型还必须持有蓝牙 / NFC / USB / 改变网络或 Wi-Fi 状态等权限之一，本应用都不需要，
 * 所以改用不需要额外权限的 specialUse（见清单里的用途说明）。
 *
 * 如果系统不允许启动前台服务（例如 Android 12+ 不允许从后台启动），退回普通服务：
 * 界面在前台时连接照常，只是切到后台后更容易被系统回收。
 *
 * 什么时候能停掉自己，见 [ForegroundServicePolicy]：用 startForegroundService() 启动的服务，
 * 必须先调用过 startForeground()，否则一停整个应用就会崩溃。会话在服务进入前台之前就结束了的情况
 * （信令服务一连上就拒绝）是靠这条规则处理的。
 */
class RemoteSessionService : Service() {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private var foreground = false

    override fun onBind(intent: Intent?): IBinder? = null

    @OptIn(ExperimentalCoroutinesApi::class)
    override fun onCreate() {
        super.onCreate()
        scope.launch {
            SessionManager.current
                .flatMapLatest { controller -> controller?.state ?: flowOf(SessionState()) }
                .collect { state ->
                    when (ForegroundServicePolicy.onState(foreground, state.phase)) {
                        // 会话结束：撤掉常驻通知。结束原因由界面展示。
                        ForegroundServicePolicy.Step.STOP -> stopForegroundAndSelf()

                        // 更新通知上的状态文字。
                        ForegroundServicePolicy.Step.UPDATE ->
                            getSystemService(NotificationManager::class.java)
                                ?.notify(NOTIFICATION_ID, buildNotification(notificationText(state)))

                        // 还没进入前台时会话就结束了：不能在这里停服务，等 onStartCommand 进入前台之后再收尾。
                        ForegroundServicePolicy.Step.NONE -> Unit

                        ForegroundServicePolicy.Step.PROMOTE,
                        ForegroundServicePolicy.Step.PROMOTE_THEN_STOP,
                        -> Unit
                    }
                }
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_DISCONNECT -> {
                Log.i(TAG, "disconnect requested from notification")
                SessionManager.disconnect()
                // 可能是通知栏点出来的（服务本来已经不在了）：这是普通启动，不需要前台。
                if (!foreground) stopSelf()
            }

            ACTION_PLAIN -> Unit

            // SessionManager.connect() 用 startForegroundService() 发起的启动。
            else -> when (ForegroundServicePolicy.onStart(foreground, sessionPhase())) {
                ForegroundServicePolicy.Step.PROMOTE,
                ForegroundServicePolicy.Step.PROMOTE_THEN_STOP,
                -> if (goForeground()) {
                    // 会话在这个服务启动之前就已经结束：先满足了「必须调用 startForeground」的要求，再收尾。
                    if (!ForegroundServicePolicy.sessionAlive(sessionPhase())) stopForegroundAndSelf()
                } else {
                    // startForegroundService 之后必须调用 startForeground 或者尽快停止，否则应用会被系统杀掉。
                    stopSelf()
                    try {
                        applicationContext.startService(
                            Intent(this, RemoteSessionService::class.java).setAction(ACTION_PLAIN),
                        )
                    } catch (e: Exception) {
                        Log.w(TAG, "cannot start a plain service either", e)
                    }
                }

                ForegroundServicePolicy.Step.NONE,
                ForegroundServicePolicy.Step.STOP,
                ForegroundServicePolicy.Step.UPDATE,
                -> Unit
            }
        }
        return START_NOT_STICKY
    }

    override fun onTaskRemoved(rootIntent: Intent?) {
        // 用户从最近任务里划掉了应用：视为退出，结束会话（不然通知栏里会留一个谁也不管的连接）。
        Log.i(TAG, "task removed by user")
        if (SessionManager.isActive()) SessionManager.disconnect()
        super.onTaskRemoved(rootIntent)
    }

    override fun onDestroy() {
        scope.cancel()
        super.onDestroy()
    }

    private fun sessionPhase(): SessionPhase = SessionManager.current.value?.state?.value?.phase ?: SessionPhase.IDLE

    /** 撤掉常驻通知并停掉自己。只能在前台状态下调用了 startForeground() 之后调用。 */
    private fun stopForegroundAndSelf() {
        if (foreground) {
            ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE)
            foreground = false
        }
        stopSelf()
    }

    private fun goForeground(): Boolean {
        val notification = buildNotification(notificationText(SessionManager.current.value?.state?.value ?: SessionState()))
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                ServiceCompat.startForeground(
                    this,
                    NOTIFICATION_ID,
                    notification,
                    ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE,
                )
            } else {
                startForeground(NOTIFICATION_ID, notification)
            }
            foreground = true
            Log.i(TAG, "running as a specialUse foreground service")
            return true
        } catch (e: Exception) {
            Log.e(TAG, "startForeground(specialUse) failed, falling back to a plain service", e)
            return false
        }
    }

    private fun buildNotification(text: String): Notification {
        // 点通知回到应用：会话还在进行时，入口 Activity 会直接转到远程界面。
        val open = PendingIntent.getActivity(
            this,
            0,
            packageManager.getLaunchIntentForPackage(packageName) ?: Intent(),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        val disconnect = PendingIntent.getService(
            this,
            1,
            Intent(this, RemoteSessionService::class.java).setAction(ACTION_DISCONNECT),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        return NotificationCompat.Builder(this, App.CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_stat_screen)
            .setContentTitle(getString(R.string.app_name))
            .setContentText(text)
            .setContentIntent(open)
            .setOngoing(true)
            .setSilent(true)
            .setCategory(NotificationCompat.CATEGORY_SERVICE)
            .setVisibility(NotificationCompat.VISIBILITY_PUBLIC)
            .setOnlyAlertOnce(true)
            .addAction(0, getString(R.string.service_action_disconnect), disconnect)
            .build()
    }

    /** 通知栏上的一行状态文字。 */
    private fun notificationText(state: SessionState): String = when (state.phase) {
        SessionPhase.IDLE, SessionPhase.CONNECTING ->
            if (state.reconnectAttempt > 0) getString(R.string.service_state_connecting_retry)
            else getString(R.string.session_progress_connecting)
        SessionPhase.NEGOTIATING -> getString(R.string.service_state_negotiating)
        SessionPhase.AWAITING_PAIR, SessionPhase.PAIRING -> getString(R.string.service_state_wait_pair)
        SessionPhase.PAIRED -> getString(R.string.service_state_paired, state.host?.name ?: getString(R.string.service_state_host_fallback))
        SessionPhase.PAUSED -> getString(R.string.remote_paused)
        SessionPhase.RECONNECTING -> getString(R.string.service_state_reconnecting)
        SessionPhase.ENDED -> getString(R.string.service_state_ended)
    }

    companion object {
        private const val TAG = "P2PScreen-Service"
        private const val NOTIFICATION_ID = 1001
        private const val ACTION_PLAIN = "com.p2pscreen.app.PLAIN"
        const val ACTION_DISCONNECT = "com.p2pscreen.app.DISCONNECT"
    }
}
