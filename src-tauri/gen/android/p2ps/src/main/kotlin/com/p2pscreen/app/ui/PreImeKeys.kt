package com.p2pscreen.app.ui

import android.view.KeyCharacterMap
import android.view.KeyEvent

/**
 * 按键派发的第一步（pre-IME）里，有焦点的视图先看到按键（[android.view.View.onKeyPreIme]）。系统接着才把按键交给输入法，
 * 输入法不要的再交回界面的 `dispatchKeyEvent`——控制界面的那一条把按键发给电脑。
 *
 * 这里只拦**外接物理键盘**的键：事件上带着设备号。`adb shell input` 注入的按键和输入法自己的软键都按「虚拟键盘」
 * （[KeyCharacterMap.VIRTUAL_KEYBOARD]）建，没有设备号，不算物理键盘，照常往下走——检查里用注入的按键代替在软键盘上打字。
 * [send] 返回 false（协议不支持这个键，比如返回、音量）时也不拦。
 *
 * 返回 true 表示这个键已经发给电脑，有焦点的视图和输入法都不要再处理它。有焦点的视图可能是输入框（开着的时候），也可能是
 * 画面（输入框关掉之后焦点挪回画面）：两种情况下外接键盘的行为都和没有输入框时一样。
 */
internal fun beforeImeHardwareKey(event: KeyEvent, send: (KeyEvent) -> Boolean): Boolean =
    event.deviceId != KeyCharacterMap.VIRTUAL_KEYBOARD && send(event)
