package com.p2pscreen.core.input

/**
 * `android.view.KeyEvent` 里与本模块有关的常量。这里只保存数值，不依赖 Android 类，
 * 所以手势和按键逻辑可以在普通 JVM 上测试。app 模块的单元测试会逐个核对这些值与真实常量一致
 * （见 AndroidKeycodeConsistencyTest）。
 */
object AndroidKeycode {
    const val ACTION_DOWN = 0
    const val ACTION_UP = 1
    const val ACTION_MULTIPLE = 2

    /** KEYCODE_UNKNOWN：没有对应键码的键，或者只带字符的事件。 */
    const val UNKNOWN = 0

    const val DIGIT_0 = 7
    const val DIGIT_1 = 8
    const val DIGIT_2 = 9
    const val DIGIT_3 = 10
    const val DIGIT_4 = 11
    const val DIGIT_5 = 12
    const val DIGIT_6 = 13
    const val DIGIT_7 = 14
    const val DIGIT_8 = 15
    const val DIGIT_9 = 16

    const val A = 29
    const val B = 30
    const val C = 31
    const val D = 32
    const val E = 33
    const val F = 34
    const val G = 35
    const val H = 36
    const val I = 37
    const val J = 38
    const val K = 39
    const val L = 40
    const val M = 41
    const val N = 42
    const val O = 43
    const val P = 44
    const val Q = 45
    const val R = 46
    const val S = 47
    const val T = 48
    const val U = 49
    const val V = 50
    const val W = 51
    const val X = 52
    const val Y = 53
    const val Z = 54

    const val COMMA = 55
    const val PERIOD = 56
    const val ALT_LEFT = 57
    const val ALT_RIGHT = 58
    const val SHIFT_LEFT = 59
    const val SHIFT_RIGHT = 60
    const val TAB = 61
    const val SPACE = 62
    const val ENTER = 66
    const val DEL = 67
    const val GRAVE = 68
    const val MINUS = 69
    const val EQUALS = 70
    const val LEFT_BRACKET = 71
    const val RIGHT_BRACKET = 72
    const val BACKSLASH = 73
    const val SEMICOLON = 74
    const val APOSTROPHE = 75
    const val SLASH = 76
    const val PLUS = 81
    const val PAGE_UP = 92
    const val PAGE_DOWN = 93
    const val ESCAPE = 111
    const val FORWARD_DEL = 112
    const val CTRL_LEFT = 113
    const val CTRL_RIGHT = 114
    const val CAPS_LOCK = 115
    const val META_LEFT = 117
    const val META_RIGHT = 118
    const val MOVE_HOME = 122
    const val MOVE_END = 123
    const val INSERT = 124

    const val DPAD_UP = 19
    const val DPAD_DOWN = 20
    const val DPAD_CENTER = 23
    const val DPAD_LEFT = 21
    const val DPAD_RIGHT = 22

    const val F1 = 131
    const val F2 = 132
    const val F3 = 133
    const val F4 = 134
    const val F5 = 135
    const val F6 = 136
    const val F7 = 137
    const val F8 = 138
    const val F9 = 139
    const val F10 = 140
    const val F11 = 141
    const val F12 = 142

    const val NUMPAD_0 = 144
    const val NUMPAD_9 = 153
    const val NUMPAD_DIVIDE = 154
    const val NUMPAD_MULTIPLY = 155
    const val NUMPAD_SUBTRACT = 156
    const val NUMPAD_ADD = 157
    const val NUMPAD_DOT = 158
    const val NUMPAD_COMMA = 159
    const val NUMPAD_ENTER = 160
    const val NUMPAD_EQUALS = 161

    /** `KeyEvent.getMetaState()` 里表示「修饰键当前按着」的位。 */
    const val META_SHIFT_ON = 0x1
    const val META_ALT_ON = 0x2
    const val META_CTRL_ON = 0x1000
    const val META_META_ON = 0x10000
}
