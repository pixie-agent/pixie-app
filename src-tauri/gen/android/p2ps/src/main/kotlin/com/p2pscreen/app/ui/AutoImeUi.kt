package com.p2pscreen.app.ui

import android.os.Build
import android.view.View
import android.view.inputmethod.InputMethodManager
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import com.p2pscreen.app.databinding.P2psActivityRemoteBinding
import com.p2pscreen.app.session.AutoImeController

/**
 * 控制界面里和输入法有关的几件事，给 [AutoImeController] 当界面（规则和时序都不在这里）：
 * - 弹出 / 收起输入法，连同控制界面上的输入框（弹输入法就是打开输入框；输入框跟着键盘走：输入法一收起输入框就没了，
 *   不管是谁收的——键盘自己的收起键、返回键、切到别的 App 再回来）；
 * - 输入法弹出、收起时界面怎么让位；
 * - 把系统报告的输入法显示状态交给控制器。
 *
 * **画面不因为输入法挪动。** Android 11 起窗口铺到屏幕边缘，系统不因为输入法缩小窗口：输入法弹出时画面
 * 留在原处（不被挤小，也不重新排版，触摸坐标不变），只把输入框抬到输入法上面（紧挨着键盘）。
 * 更早的系统由系统缩小整个窗口，画面会跟着变。
 */
internal class AutoImeUi(
    private val activity: RemoteActivity,
    private val binding: P2psActivityRemoteBinding,
) : AutoImeController.Host {
    /** 输入法此刻盖住窗口下部多少像素（它下沿的边衬）；-1 表示还没拿到过。输入法的动画过程中每一帧都在变。 */
    var imeBottom: Int = -1
        private set

    /**
     * 导航栏在窗口下部占多少像素（系统报给窗口的导航栏边衬：手势导航 24dp，三键导航 48dp）。Android 11 起窗口铺到屏幕边缘，
     * 这一条也在窗口里：输入框不压在它上面（core 的 BottomBars）。这是按系统的摆法摆的，不是修哪个量到的毛病——
     * 贴着底边的输入框在模拟器上点得到（BottomBars 的说明）。
     * 更早的系统自己把窗口缩小，窗口里没有这一条，这里是 0。
     */
    var navigationBottom: Int = 0
        private set

    private var imeShown = false

    override fun showIme() {
        val edit = binding.composeEdit
        activity.showComposeBox()
        edit.requestFocus()
        // 等下一帧布局完成、输入法绑定到这个视图之后再弹出。
        edit.post { if (edit.hasFocus()) showKeyboard(edit) }
    }

    override fun hideIme() {
        hideKeyboard()
        activity.hideComposeBox()
    }

    override fun dismissIme() {
        hideKeyboard()
    }

    /** 输入法被收起来了（不是控制器让它收的：键盘自己的收起键、返回键、窗口没了焦点）：输入框跟着没了，没发的字留在草稿里。 */
    override fun boxGone() {
        activity.hideComposeBox()
    }

    /** 电脑上的焦点是不是密码框：输入框按密码框处理（输入类型、输入法不学习）。 */
    override fun secureInput(secure: Boolean) {
        activity.composeKind(secure)
    }

    /** 窗口的边衬变了（界面的边衬监听调用）。返回输入法此刻是否开着。 */
    fun onInsets(insets: WindowInsetsCompat): Boolean {
        val visible = insets.isVisible(WindowInsetsCompat.Type.ime())
        navigationBottom = insets.getInsets(WindowInsetsCompat.Type.systemBars()).bottom.coerceAtLeast(0)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) liftAboveIme(insets.getInsets(WindowInsetsCompat.Type.ime()).bottom)
        // 输入法刚被收起来：组字里的文字定稿，它才算在草稿里（用户以为已经上屏了）。输入框本身跟着一起没了（控制器的 boxGone）。
        if (imeShown && !visible) activity.composeImeHidden()
        imeShown = visible
        return visible
    }

    /**
     * 输入法弹出、收起的动画过程中每一帧的位置（界面的边衬动画监听调用）。
     * 不跟动画的话系统要到动画结束才报一次：输入框先贴在屏幕底边、被升起来的键盘盖住，最后才跳到键盘上面；
     * 收起的时候反过来，输入框会留在原地到最后才消失。跟着动画走，输入框一直是紧挨着键盘的那一条。
     */
    fun onInsetsProgress(insets: WindowInsetsCompat) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) liftAboveIme(insets.getInsets(WindowInsetsCompat.Type.ime()).bottom)
    }

    private fun showKeyboard(view: View) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            WindowCompat.getInsetsController(activity.window, view).show(WindowInsetsCompat.Type.ime())
        } else {
            @Suppress("DEPRECATION")
            activity.getSystemService(InputMethodManager::class.java).showSoftInput(view, InputMethodManager.SHOW_IMPLICIT)
        }
    }

    // 输入框关掉之后它不在窗口里了（RemoteActivity.hideComposeBox），这里用一直在窗口里的根视图去找窗口。
    private fun hideKeyboard() {
        WindowCompat.getInsetsController(activity.window, binding.root).hide(WindowInsetsCompat.Type.ime())
    }

    private fun liftAboveIme(bottom: Int) {
        if (bottom == imeBottom) return
        imeBottom = bottom
        place()
    }

    /** 输入框打开的时候界面调用：按现在知道的输入法和导航栏的高度把输入框再摆一次。 */
    fun place() {
        activity.placeBottomBars(imeBottom, navigationBottom)
    }
}
