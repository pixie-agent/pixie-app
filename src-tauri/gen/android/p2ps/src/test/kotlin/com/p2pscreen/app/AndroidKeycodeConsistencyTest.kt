package com.p2pscreen.app

import android.view.KeyEvent
import com.p2pscreen.core.input.AndroidKeycode
import java.lang.reflect.Modifier
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * core 模块不依赖 Android，所以把用到的 `android.view.KeyEvent` 常量抄了一份（[AndroidKeycode]）。
 * 这里用真实的 Android 常量逐个核对，防止抄错或者平台改了数值。
 */
class AndroidKeycodeConsistencyTest {
    private fun realConstant(name: String): Int {
        val fieldName = when {
            // ACTION_DOWN、META_SHIFT_ON 等名字与 KeyEvent 里的一样；META_LEFT 是键码。
            name.startsWith("ACTION_") || name.endsWith("_ON") -> name
            // 数字键在 Android 里叫 KEYCODE_0 … KEYCODE_9。
            name.startsWith("DIGIT_") -> "KEYCODE_" + name.removePrefix("DIGIT_")
            else -> "KEYCODE_$name"
        }
        return KeyEvent::class.java.getField(fieldName).getInt(null)
    }

    @Test
    fun `every constant equals the real KeyEvent constant`() {
        val mismatches = AndroidKeycode::class.java.declaredFields
            .filter { it.type == Int::class.javaPrimitiveType && Modifier.isStatic(it.modifiers) }
            .map { it.name to (it.getInt(null) to realConstant(it.name)) }
            .filter { (_, values) -> values.first != values.second }
        assertEquals("与 android.view.KeyEvent 不一致的常量", emptyList<Pair<String, Pair<Int, Int>>>(), mismatches)
    }

    @Test
    fun `the check actually covers a meaningful number of constants`() {
        val names = AndroidKeycode::class.java.declaredFields
            .filter { it.type == Int::class.javaPrimitiveType && Modifier.isStatic(it.modifiers) }
            .map { it.name }
        assertTrue("只核对了 ${names.size} 个常量", names.size >= 80)
        assertTrue("ACTION_UP" in names)
        assertTrue("META_META_ON" in names)
    }
}
