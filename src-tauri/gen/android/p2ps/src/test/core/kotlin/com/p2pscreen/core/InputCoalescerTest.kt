package com.p2pscreen.core.input

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class InputCoalescerTest {
    private val c = InputCoalescer()

    private fun feed(vararg events: InputEvent) = events.forEach(c::offer)

    @Test
    fun `consecutive absolute moves keep only the latest`() {
        feed(InputEvent.Move(0.1f, 0.1f), InputEvent.Move(0.2f, 0.3f), InputEvent.Move(0.4f, 0.5f))
        assertEquals(listOf(InputEvent.Move(0.4f, 0.5f)), c.drain())
    }

    @Test
    fun `consecutive relative moves are summed`() {
        feed(InputEvent.RelativeMove(1f, 2f), InputEvent.RelativeMove(-0.5f, 1f), InputEvent.RelativeMove(0.25f, -5f))
        val out = c.drain()
        assertEquals(1, out.size)
        val m = out[0] as InputEvent.RelativeMove
        assertEquals(0.75f, m.dx, 0.0001f)
        assertEquals(-2f, m.dy, 0.0001f)
    }

    @Test
    fun `wheel events of the same phase are summed and other phases stay separate`() {
        feed(
            InputEvent.Scroll(0f, -3.25f, ScrollPhase.BEGIN),
            InputEvent.Scroll(0f, -6.5f, ScrollPhase.CHANGE),
            InputEvent.Scroll(0f, -1f, ScrollPhase.CHANGE),
            InputEvent.Scroll(0f, -0.5f, ScrollPhase.CHANGE),
            InputEvent.Scroll(0f, 0f, ScrollPhase.END),
            InputEvent.Scroll(0f, -4.2f, ScrollPhase.MOMENTUM),
            InputEvent.Scroll(0f, -3f, ScrollPhase.MOMENTUM),
        )
        assertEquals(
            listOf(
                InputEvent.Scroll(0f, -3.25f, ScrollPhase.BEGIN),
                InputEvent.Scroll(0f, -8f, ScrollPhase.CHANGE),
                InputEvent.Scroll(0f, 0f, ScrollPhase.END),
                InputEvent.Scroll(0f, -7.2f, ScrollPhase.MOMENTUM),
            ),
            c.drain(),
        )
    }

    @Test
    fun `moves are never reordered across a button event`() {
        feed(
            InputEvent.Move(0.1f, 0.1f),
            InputEvent.ButtonDown(MouseButton.LEFT),
            InputEvent.Move(0.2f, 0.2f),
            InputEvent.Move(0.3f, 0.3f),
        )
        assertEquals(
            listOf(
                InputEvent.Move(0.1f, 0.1f),
                InputEvent.ButtonDown(MouseButton.LEFT),
                InputEvent.Move(0.3f, 0.3f),
            ),
            c.drain(),
        )
    }

    @Test
    fun `a move and a relative move are not merged with each other`() {
        feed(InputEvent.Move(0.5f, 0.5f), InputEvent.RelativeMove(1f, 1f))
        assertEquals(listOf(InputEvent.Move(0.5f, 0.5f), InputEvent.RelativeMove(1f, 1f)), c.drain())
    }

    @Test
    fun `drain empties the buffer and clear discards it`() {
        feed(InputEvent.Move(0.1f, 0.1f))
        assertFalse(c.isEmpty)
        c.drain()
        assertTrue(c.isEmpty)
        assertEquals(emptyList<InputEvent>(), c.drain())
        feed(InputEvent.Move(0.1f, 0.1f), InputEvent.KeyPress(Key.ESCAPE, emptySet()))
        c.clear()
        assertTrue(c.isEmpty)
    }

    @Test
    fun `only high frequency events are coalescible`() {
        assertTrue(InputEvent.Move(0f, 0f).isCoalescible())
        assertTrue(InputEvent.RelativeMove(0f, 0f).isCoalescible())
        assertTrue(InputEvent.Scroll(0f, 0f, ScrollPhase.END).isCoalescible())
        assertFalse(InputEvent.Click(MouseButton.LEFT, 0f, 0f).isCoalescible())
        assertFalse(InputEvent.ButtonDown(MouseButton.LEFT).isCoalescible())
        assertFalse(InputEvent.Text("a").isCoalescible())
        assertFalse(InputEvent.KeyPress(Key.A, emptySet()).isCoalescible())
        assertFalse(InputEvent.ReleaseAll.isCoalescible())
    }
}
