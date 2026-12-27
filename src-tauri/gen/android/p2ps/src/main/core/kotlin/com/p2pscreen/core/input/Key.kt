package com.p2pscreen.core.input

/**
 * 不可打印的键和组合键用到的按键。名字就是 PROTOCOL.md 第 11 节 `key` 字段的取值（全部小写），
 * 宿主按美式（US ANSI）键盘布局映射到 macOS 虚拟键码。
 *
 * [plain] / [shifted] 是这个键在美式布局下（不按 / 按住 Shift 时）输入的字符，仅用于把字符反查成按键。
 */
enum class Key(val wireName: String, val plain: Char? = null, val shifted: Char? = null) {
    A("a", 'a', 'A'),
    B("b", 'b', 'B'),
    C("c", 'c', 'C'),
    D("d", 'd', 'D'),
    E("e", 'e', 'E'),
    F("f", 'f', 'F'),
    G("g", 'g', 'G'),
    H("h", 'h', 'H'),
    I("i", 'i', 'I'),
    J("j", 'j', 'J'),
    K("k", 'k', 'K'),
    L("l", 'l', 'L'),
    M("m", 'm', 'M'),
    N("n", 'n', 'N'),
    O("o", 'o', 'O'),
    P("p", 'p', 'P'),
    Q("q", 'q', 'Q'),
    R("r", 'r', 'R'),
    S("s", 's', 'S'),
    T("t", 't', 'T'),
    U("u", 'u', 'U'),
    V("v", 'v', 'V'),
    W("w", 'w', 'W'),
    X("x", 'x', 'X'),
    Y("y", 'y', 'Y'),
    Z("z", 'z', 'Z'),
    D0("0", '0', ')'),
    D1("1", '1', '!'),
    D2("2", '2', '@'),
    D3("3", '3', '#'),
    D4("4", '4', '$'),
    D5("5", '5', '%'),
    D6("6", '6', '^'),
    D7("7", '7', '&'),
    D8("8", '8', '*'),
    D9("9", '9', '('),
    F1("f1"), F2("f2"), F3("f3"), F4("f4"), F5("f5"), F6("f6"),
    F7("f7"), F8("f8"), F9("f9"), F10("f10"), F11("f11"), F12("f12"),
    SPACE("space", ' '),
    ENTER("enter", '\n', '\r'),
    TAB("tab", '\t'),
    BACKSPACE("backspace", '\b'),
    DELETE("delete"),
    ESCAPE("escape"),
    CAPS_LOCK("capslock"),
    INSERT("insert"),
    LEFT("left"),
    UP("up"),
    RIGHT("right"),
    DOWN("down"),
    HOME("home"),
    END("end"),
    PAGE_UP("pageup"),
    PAGE_DOWN("pagedown"),
    BACKQUOTE("backquote", '`', '~'),
    MINUS("minus", '-', '_'),
    EQUAL("equal", '=', '+'),
    BRACKET_LEFT("bracketleft", '[', '{'),
    BRACKET_RIGHT("bracketright", ']', '}'),
    BACKSLASH("backslash", '\\', '|'),
    SEMICOLON("semicolon", ';', ':'),
    QUOTE("quote", '\'', '"'),
    COMMA("comma", ',', '<'),
    PERIOD("period", '.', '>'),
    SLASH("slash", '/', '?');

    companion object {
        private val byName: Map<String, Key> = entries.associateBy { it.wireName }
        private val byPlain: Map<Char, Key> = entries.filter { it.plain != null }.associateBy { it.plain!! }
        private val byShifted: Map<Char, Key> = entries.filter {
            it.shifted != null && it.shifted != it.plain && !it.shifted!!.isISOControl()
        }
            .associateBy { it.shifted!! }

        /** 按协议里的按键名查找；找不到返回 null（表外的名字会被宿主忽略，这里也不发）。 */
        fun fromWireName(name: String): Key? = byName[name]

        /** 把美式布局下的一个字符反查成「按键 + 是否需要 Shift」。控制字符里只认回车、Tab、退格。 */
        fun strokeFor(c: Char): KeyStroke? {
            byPlain[c]?.let { return KeyStroke(it, false) }
            byShifted[c]?.let { return KeyStroke(it, true) }
            return when (c) {
                '\r' -> KeyStroke(ENTER, false)
                '\b' -> KeyStroke(BACKSPACE, false)
                '\u007F' -> KeyStroke(DELETE, false)
                else -> null
            }
        }
    }
}

/** 一个按键以及它是否需要配合 Shift 才能打出某个字符。 */
data class KeyStroke(val key: Key, val shift: Boolean)
