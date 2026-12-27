package com.p2pscreen.core.ui

import com.p2pscreen.core.geometry.PixelRect

/** 屏幕上的一个点（像素）。 */
data class Spot(val x: Float, val y: Float)

/**
 * 控制界面上入口（小把手）的位置（android/docs/phone-ux.md）。纯计算，不碰 Android。
 *
 * 位置记成两个 0..1 的数：把手中心在它「能活动的范围」（窗口去掉把手自己的半宽、半高）里的横向、纵向比例。
 * 这么记是为了转屏之后还在相对同一个地方：竖屏时贴着右沿、离顶边 30%，转成横屏还是贴着右沿、离顶边 30%。
 */
object HandlePlacement {
    /** 默认位置：贴着屏幕右沿（右撇子的拇指够得着的一侧），离顶边 30%。 */
    const val DEFAULT_X = 1f
    const val DEFAULT_Y = 0.30f

    /**
     * 把手的中心。比例 [nx]、[ny] 超出 0..1 的按 0..1 算，算出来的中心保证整个把手落在 [area] 里
     * （[halfW]、[halfH] 是把手的半宽、半高）。范围比把手还小的时候居中。
     */
    fun place(nx: Float, ny: Float, area: PixelRect, halfW: Float, halfH: Float): Spot {
        val left = area.left + halfW
        val right = area.right - halfW
        val top = area.top + halfH
        val bottom = area.bottom - halfH
        return Spot(
            if (right <= left) (left + right) / 2f else left + nx.coerceIn(0f, 1f) * (right - left),
            if (bottom <= top) (top + bottom) / 2f else top + ny.coerceIn(0f, 1f) * (bottom - top),
        )
    }

    /** [place] 的逆运算：把手的中心在窗口的 [x]、[y]（像素）时，对应的比例是多少；落在范围外面的按最近的边算。 */
    fun normalize(x: Float, y: Float, area: PixelRect, halfW: Float, halfH: Float): Spot {
        val left = area.left + halfW
        val right = area.right - halfW
        val top = area.top + halfH
        val bottom = area.bottom - halfH
        return Spot(
            if (right <= left) 0.5f else ((x - left) / (right - left)).coerceIn(0f, 1f),
            if (bottom <= top) 0.5f else ((y - top) / (bottom - top)).coerceIn(0f, 1f),
        )
    }
}

/**
 * 控制面板（0.2.5）和画面各占窗口的哪一块。纯计算，不碰 Android。
 *
 * 面板开着时**不盖画面**（主人 2026-12-26 的要求：按快捷键的时候要看得见正在操作的那块电脑屏幕）：
 * 面板是贴着右沿的一条（竖屏窄些、横屏宽些，宽窄由界面按按键放得下传进来），画面缩到它左边的空间里、
 * 保持比例完整显示（缩放摆放是界面的事），两块的矩形不重叠——[video] 的右沿就是 [panel] 的左沿。
 * 面板收起时界面把画面放回整个窗口（[video] 恢复成整个窗口）。
 *
 * [top]（状态栏、刘海）和 [bottom]（输入法、输入框）占掉的地方不给面板：面板在这些地方的上 / 下面。
 * 画面（[video]）仍然铺满整个窗口的高度：画面是保持比例显示的，多出来的地方是黑边，输入法弹着时画面也照旧
 * 在它下面（输入框那条抬在输入法上面，见 BottomBars；面板和键盘不同时开，[bottom] 只有输入法开着又还
 * 没把面板收起来的那一小会儿不是 0）。
 *
 * 宽度最多 [maxWidth]（竖屏是按键放得下的窄条，横屏是宽些的一条），但左边至少给画面留 [minVisible]
 * （窗口比这还窄时面板宽就是 0，等于没开）。面板的高度是能用的那一整条，不够放下按键时在面板里面滚动。
 */
data class PanelLayout(
    /** 面板占的矩形（贴着右沿的一条；[top] 是它上面让开的边衬）。 */
    val panel: PixelRect,

    /** 画面缩进去之后待的那一块：窗口去掉面板占的那一条（宽度方向），高度铺满整个窗口。 */
    val video: PixelRect,
)

object PanelSheet {
    fun split(rootWidth: Int, rootHeight: Int, top: Int, bottom: Int, maxWidth: Int, minVisible: Int): PanelLayout {
        val usable = (rootHeight - top - bottom).coerceAtLeast(0)
        val width = minOf(maxWidth.coerceAtLeast(0), (rootWidth - minVisible).coerceAtLeast(0))
        val panel = PixelRect(
            (rootWidth - width).toFloat(),
            top.toFloat(),
            rootWidth.toFloat(),
            (top + usable).toFloat(),
        )
        // 画面从右边让出面板占的那一条，左沿、上沿都不动（触摸换算按容器坐标算，容器不挪，坐标就不变）。
        val video = PixelRect(0f, 0f, (rootWidth - width).toFloat(), rootHeight.toFloat())
        return PanelLayout(panel, video)
    }
}

/**
 * 返回键现在该做什么（android/docs/phone-ux.md）。纯计算，不碰 Android。
 *
 * 顺序：键盘开着，先收键盘和输入框；面板开着，先收面板；两样都没开才是「再按一次退出」。
 * 输入框跟着键盘走（键盘收起输入框就没了），所以正常情况下不会出现「输入框开着、键盘没开」；
 * 真出现了（刚请求弹出键盘、系统还没报显示出来的时候按了返回键）只把输入框收掉。
 */
object BackOrder {
    enum class Action {
        /** 收起输入法：输入框跟着一起消失（系统报告输入法收起来之后界面把输入框拿走）。 */
        DISMISS_KEYBOARD,

        /** 只收输入框（输入法本来就没开着）。 */
        CLOSE_BOX,

        /** 收起控制面板。 */
        CLOSE_PANEL,

        /** 两样都没开：轮到「再按一次退出」，由界面按两次返回键的间隔决定走不走。 */
        EXIT,
    }

    fun decide(keyboardShown: Boolean, boxShown: Boolean, panelOpen: Boolean): Action = when {
        keyboardShown -> Action.DISMISS_KEYBOARD
        boxShown -> Action.CLOSE_BOX
        panelOpen -> Action.CLOSE_PANEL
        else -> Action.EXIT
    }
}
