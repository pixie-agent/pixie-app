package com.p2pscreen.app.settings

import android.content.Context
import android.content.SharedPreferences
import android.os.Build
import com.p2pscreen.core.geometry.FitMode
import com.p2pscreen.core.gesture.GestureConfig
import com.p2pscreen.core.gesture.TouchMode
import com.p2pscreen.core.protocol.Json
import com.p2pscreen.core.protocol.PairCooldownRecord
import com.p2pscreen.core.protocol.QualityLevel
import com.p2pscreen.core.ui.HandlePlacement

/** 屏幕方向：跟随系统，或固定横屏。 */
enum class OrientationMode {
    SYSTEM,
    LANDSCAPE,
}

/**
 * 最近连接过的电脑。不保存配对码和配对令牌（它们能让一条连接直接完成配对，而且宿主每次启动后都会变）。
 *
 * @property guest 跨网络地址的访客凭据（PROTOCOL.md 2、附录 B）。它只用来进入信令服务的房间，有了它仍然要输入配对码
 *   才能配对；不保存的话跨网络的电脑就没法从「最近连接」里重连（服务会回 unauthorized），所以只保存它。
 *   局域网的电脑没有，为 null。
 */
data class RecentTarget(
    val address: String,
    val room: String,
    val name: String,
    val time: Long,
    val guest: String? = null,
)

/**
 * 用户设置，存在 SharedPreferences 里。只保存行为偏好；例外有两处：「最近连接」里的访客凭据（见 [RecentTarget.guest]）
 * 和还没结束的配对冷却（见 [pairCooldowns]）。
 */
class AppSettings(context: Context) {
    private val prefs: SharedPreferences = context.getSharedPreferences("settings", Context.MODE_PRIVATE)

    var touchMode: TouchMode
        get() = if (prefs.getString(KEY_TOUCH_MODE, "absolute") == "trackpad") TouchMode.TRACKPAD else TouchMode.ABSOLUTE
        set(value) = prefs.edit().putString(KEY_TOUCH_MODE, if (value == TouchMode.TRACKPAD) "trackpad" else "absolute").apply()

    var naturalScroll: Boolean
        get() = prefs.getBoolean(KEY_NATURAL_SCROLL, true)
        set(value) = prefs.edit().putBoolean(KEY_NATURAL_SCROLL, value).apply()

    /** 滚动速度倍率：1 表示手指移动多少、画面内容就移动多少。 */
    var scrollSpeed: Float
        get() = prefs.getString(KEY_SCROLL_SPEED, "1.0")?.toFloatOrNull()?.coerceIn(MIN_SPEED, MAX_SPEED) ?: 1f
        set(value) = prefs.edit().putString(KEY_SCROLL_SPEED, value.coerceIn(MIN_SPEED, MAX_SPEED).toString()).apply()

    var inertia: Boolean
        get() = prefs.getBoolean(KEY_INERTIA, true)
        set(value) = prefs.edit().putBoolean(KEY_INERTIA, value).apply()

    /** 触控板模式下手指位移 → 鼠标位移的倍率。 */
    var trackpadSpeed: Float
        get() = prefs.getString(KEY_TRACKPAD_SPEED, "1.0")?.toFloatOrNull()?.coerceIn(MIN_SPEED, MAX_SPEED) ?: 1f
        set(value) = prefs.edit().putString(KEY_TRACKPAD_SPEED, value.coerceIn(MIN_SPEED, MAX_SPEED).toString()).apply()

    /** 放大之后双指同向拖动：true = 移动画面（默认），false = 仍然是滚动。 */
    var panWhenZoomed: Boolean
        get() = prefs.getBoolean(KEY_PAN_WHEN_ZOOMED, true)
        set(value) = prefs.edit().putBoolean(KEY_PAN_WHEN_ZOOMED, value).apply()

    /** 手指按下时在手指处显示一个短暂的圆点（本机的触摸反馈）。 */
    var touchFeedback: Boolean
        get() = prefs.getBoolean(KEY_TOUCH_FEEDBACK, true)
        set(value) = prefs.edit().putBoolean(KEY_TOUCH_FEEDBACK, value).apply()

    /**
     * 上一次放大到的倍数：双指按住切换到「放大」时用它。只是看画面的偏好，不是凭据；
     * 读不出来或者超出范围时回到默认的 2 倍。
     */
    var lastZoom: Float
        get() = prefs.getString(KEY_LAST_ZOOM, null)?.toFloatOrNull()?.takeIf { it > 1f }?.coerceAtMost(MAX_ZOOM) ?: DEFAULT_ZOOM
        set(value) = prefs.edit().putString(KEY_LAST_ZOOM, value.coerceIn(DEFAULT_ZOOM, MAX_ZOOM).toString()).apply()

    var fitMode: FitMode
        get() = when (prefs.getString(KEY_FIT_MODE, "fit")) {
            "crop" -> FitMode.CROP
            "stretch" -> FitMode.STRETCH
            else -> FitMode.FIT
        }
        set(value) = prefs.edit().putString(KEY_FIT_MODE, value.name.lowercase()).apply()

    var orientation: OrientationMode
        get() = if (prefs.getString(KEY_ORIENTATION, "system") == "landscape") OrientationMode.LANDSCAPE else OrientationMode.SYSTEM
        set(value) = prefs.edit().putString(KEY_ORIENTATION, value.name.lowercase()).apply()

    /** 画质偏好。电脑端支持 quality 扩展时，配对后发送给宿主。 */
    var quality: QualityLevel
        get() = QualityLevel.fromWireName(prefs.getString(KEY_QUALITY, "auto")) ?: QualityLevel.AUTO
        set(value) = prefs.edit().putString(KEY_QUALITY, value.wireName).apply()

    /** 点了电脑画面上的输入框时自动弹出输入法（PROTOCOL.md 8.7）。默认开。 */
    var autoImeKeyboard: Boolean
        get() = prefs.getBoolean(KEY_AUTO_IME_KEYBOARD, true)
        set(value) = prefs.edit().putBoolean(KEY_AUTO_IME_KEYBOARD, value).apply()

    var haptics: Boolean
        get() = prefs.getBoolean(KEY_HAPTICS, true)
        set(value) = prefs.edit().putBoolean(KEY_HAPTICS, value).apply()

    /** 打开控制面板时在面板顶上显示延迟、分辨率（0.2.4 之前是常驻在控制界面顶部）。 */
    var showStats: Boolean
        get() = prefs.getBoolean(KEY_SHOW_STATS, false)
        set(value) = prefs.edit().putBoolean(KEY_SHOW_STATS, value).apply()

    /** 点了「发送」（输入框那一行的「发送」键，或者输入法的发送键）之后把键盘收起来，输入框跟着没了。默认关：键盘一直开着。 */
    var sendHidesIme: Boolean
        get() = prefs.getBoolean(KEY_SEND_HIDES_IME, false)
        set(value) = prefs.edit().putBoolean(KEY_SEND_HIDES_IME, value).apply()

    /**
     * 控制面板的入口（小把手）在哪：把手中心在它能活动的范围里的横向、纵向比例，0..1（怎么算在 core 的 [HandlePlacement]）。
     * 用户拖着挪过才写；没写过、读不出来时是默认位置（贴着屏幕右沿、离顶边 30%）。
     */
    var handleX: Float
        get() = prefs.getString(KEY_HANDLE_X, null)?.toFloatOrNull()?.coerceIn(0f, 1f) ?: HandlePlacement.DEFAULT_X
        set(value) = prefs.edit().putString(KEY_HANDLE_X, value.coerceIn(0f, 1f).toString()).apply()

    var handleY: Float
        get() = prefs.getString(KEY_HANDLE_Y, null)?.toFloatOrNull()?.coerceIn(0f, 1f) ?: HandlePlacement.DEFAULT_Y
        set(value) = prefs.edit().putString(KEY_HANDLE_Y, value.coerceIn(0f, 1f).toString()).apply()

    /** 显示在电脑端设备列表里的名字。 */
    var deviceName: String
        get() = prefs.getString(KEY_DEVICE_NAME, null)?.takeIf { it.isNotBlank() }
            ?: Build.MODEL.takeIf { it.isNotBlank() } ?: "Android"
        set(value) = prefs.edit().putString(KEY_DEVICE_NAME, value.trim().take(64)).apply()

    /** 切到后台时保持连接（仍然会立刻松开所有按键）。 */
    var keepInBackground: Boolean
        get() = prefs.getBoolean(KEY_KEEP_IN_BACKGROUND, true)
        set(value) = prefs.edit().putBoolean(KEY_KEEP_IN_BACKGROUND, value).apply()

    /** 由当前设置生成手势参数。带 Px 的量按屏幕密度从 dp 换算。 */
    fun gestureConfig(density: Float): GestureConfig = GestureConfig(
        mode = touchMode,
        touchSlopPx = 10f * density,
        doubleTapSlopPx = 40f * density,
        naturalScroll = naturalScroll,
        scrollSpeed = scrollSpeed,
        inertia = inertia,
        trackpadSpeed = trackpadSpeed,
        pinchSlopPx = PINCH_SLOP_DP * density,
        panWhenZoomed = panWhenZoomed,
    )

    // ------------------------------------------------------------------ 最近连接

    val recentTargets: List<RecentTarget>
        get() {
            val raw = prefs.getString(KEY_RECENT, null) ?: return emptyList()
            return try {
                (Json.parse(raw) as? List<*>)?.mapNotNull { item ->
                    val entry = item as? Map<*, *> ?: return@mapNotNull null
                    val address = entry["address"] as? String ?: return@mapNotNull null
                    RecentTarget(
                        address = address,
                        room = entry["room"] as? String ?: "",
                        name = entry["name"] as? String ?: "",
                        time = (entry["time"] as? Number)?.toLong() ?: 0L,
                        guest = entry["guest"] as? String,
                    )
                } ?: emptyList()
            } catch (e: Exception) {
                emptyList()
            }
        }

    fun addRecentTarget(address: String, room: String, name: String, guest: String? = null) {
        val kept = recentTargets.filterNot { it.address == address && it.room == room }
        val updated = listOf(RecentTarget(address, room, name, System.currentTimeMillis(), guest)) + kept
        prefs.edit().putString(KEY_RECENT, encodeRecent(updated.take(MAX_RECENT))).apply()
    }

    fun removeRecentTarget(target: RecentTarget) {
        val left = recentTargets.filterNot { it == target }
        prefs.edit().putString(KEY_RECENT, encodeRecent(left)).apply()
    }

    /** 访客凭据只在有的时候才写进去：局域网的记录和旧版本写下的记录一个样。 */
    private fun encodeRecent(list: List<RecentTarget>): String {
        val items = list.map {
            val entry = linkedMapOf<String, Any>("address" to it.address, "room" to it.room, "name" to it.name, "time" to it.time)
            if (it.guest != null) entry["guest"] = it.guest
            Json.write(entry)
        }
        return "[" + items.joinToString(",") + "]"
    }

    // ------------------------------------------------------------------ 配对的冷却

    /**
     * 上次运行时还没结束的配对冷却，按电脑记（键是信令地址加房间 ID，里面的时刻是墙钟）。
     * 宿主因为配对码被猜了太多次而暂停配对时，协议要求手机至少等 5 分钟再试；App 在这期间被系统回收或者重开，
     * 剩下的时间要接着算。读不出来或者格式不对就当没有。
     */
    fun pairCooldowns(): Map<String, PairCooldownRecord> {
        val raw = prefs.getString(KEY_PAIR_COOLDOWNS, null) ?: return emptyMap()
        return try {
            (Json.parse(raw) as? Map<*, *>)?.mapNotNull { (key, value) ->
                val host = key as? String ?: return@mapNotNull null
                val entry = value as? Map<*, *> ?: return@mapNotNull null
                host to PairCooldownRecord(
                    lockoutUntil = (entry["lockoutUntil"] as? Number)?.toLong() ?: 0L,
                    codeUntil = (entry["codeUntil"] as? Number)?.toLong() ?: 0L,
                    codeLockedAt = (entry["codeLockedAt"] as? Number)?.toLong() ?: 0L,
                    codeStep = (entry["codeStep"] as? Number)?.toInt() ?: -1,
                )
            }?.toMap() ?: emptyMap()
        } catch (e: Exception) {
            emptyMap()
        }
    }

    /** 存下还在生效的冷却；没有了就把这一项删掉。 */
    fun savePairCooldowns(records: Map<String, PairCooldownRecord>) {
        val editor = prefs.edit()
        if (records.isEmpty()) {
            editor.remove(KEY_PAIR_COOLDOWNS)
        } else {
            val entries = records.map { (host, r) ->
                host to mapOf(
                    "lockoutUntil" to r.lockoutUntil,
                    "codeUntil" to r.codeUntil,
                    "codeLockedAt" to r.codeLockedAt,
                    "codeStep" to r.codeStep,
                )
            }
            editor.putString(KEY_PAIR_COOLDOWNS, Json.write(entries.toMap()))
        }
        editor.apply()
    }

    companion object {
        const val MIN_SPEED = 0.25f
        const val MAX_SPEED = 4f

        /** 两指间距变化超过多少 dp 才算捏合。 */
        const val PINCH_SLOP_DP = 15f

        /** 没放大过的时候，双指按住切换到「放大」用的倍数。 */
        const val DEFAULT_ZOOM = 2f
        const val MAX_ZOOM = 6f
        private const val MAX_RECENT = 8

        private const val KEY_TOUCH_MODE = "touch_mode"
        private const val KEY_NATURAL_SCROLL = "natural_scroll"
        private const val KEY_SCROLL_SPEED = "scroll_speed"
        private const val KEY_INERTIA = "inertia"
        private const val KEY_TRACKPAD_SPEED = "trackpad_speed"
        private const val KEY_PAN_WHEN_ZOOMED = "pan_when_zoomed"
        private const val KEY_TOUCH_FEEDBACK = "touch_feedback"
        private const val KEY_LAST_ZOOM = "last_zoom"
        private const val KEY_FIT_MODE = "fit"
        private const val KEY_ORIENTATION = "orientation"
        private const val KEY_QUALITY = "quality"
        private const val KEY_AUTO_IME_KEYBOARD = "auto_ime_keyboard"
        private const val KEY_HAPTICS = "haptics"
        private const val KEY_SHOW_STATS = "show_stats"
        private const val KEY_SEND_HIDES_IME = "send_hides_ime"
        private const val KEY_HANDLE_X = "handle_x"
        private const val KEY_HANDLE_Y = "handle_y"
        private const val KEY_DEVICE_NAME = "device_name"
        private const val KEY_KEEP_IN_BACKGROUND = "keep_in_background"
        private const val KEY_RECENT = "recent"
        private const val KEY_PAIR_COOLDOWNS = "pair_cooldowns"
    }
}
