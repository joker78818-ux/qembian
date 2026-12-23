package org.qembian.phonen70

import android.view.KeyEvent
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class KeyMapTest {
    @Test
    fun digitsAndStarPound() {
        assertEquals("0", KeyMap.androidKeyToQcode(KeyEvent.KEYCODE_0))
        assertEquals("9", KeyMap.androidKeyToQcode(KeyEvent.KEYCODE_9))
        assertEquals("5", KeyMap.androidKeyToQcode(KeyEvent.KEYCODE_NUMPAD_5))
        assertEquals("kp_multiply", KeyMap.androidKeyToQcode(KeyEvent.KEYCODE_STAR))
        assertEquals("kp_multiply", KeyMap.androidKeyToQcode(KeyEvent.KEYCODE_NUMPAD_MULTIPLY))
        assertEquals("f8", KeyMap.androidKeyToQcode(KeyEvent.KEYCODE_POUND))
        assertEquals("f8", KeyMap.androidKeyToQcode(KeyEvent.KEYCODE_NUMPAD_DIVIDE))
    }

    @Test
    fun joystickAndFunctionKeys() {
        assertEquals("up", KeyMap.androidKeyToQcode(KeyEvent.KEYCODE_DPAD_UP))
        assertEquals("down", KeyMap.androidKeyToQcode(KeyEvent.KEYCODE_DPAD_DOWN))
        assertEquals("left", KeyMap.androidKeyToQcode(KeyEvent.KEYCODE_DPAD_LEFT))
        assertEquals("right", KeyMap.androidKeyToQcode(KeyEvent.KEYCODE_DPAD_RIGHT))
        assertEquals("ret", KeyMap.androidKeyToQcode(KeyEvent.KEYCODE_DPAD_CENTER))
        assertEquals("ret", KeyMap.androidKeyToQcode(KeyEvent.KEYCODE_ENTER))
        assertEquals("kp_enter", KeyMap.androidKeyToQcode(KeyEvent.KEYCODE_NUMPAD_ENTER))
        assertEquals("f1", KeyMap.androidKeyToQcode(KeyEvent.KEYCODE_F1))
        assertEquals("f5", KeyMap.androidKeyToQcode(KeyEvent.KEYCODE_F5))
        assertEquals("f6", KeyMap.androidKeyToQcode(KeyEvent.KEYCODE_F6))
        assertEquals("f11", KeyMap.androidKeyToQcode(KeyEvent.KEYCODE_F11))
        assertEquals("esc", KeyMap.androidKeyToQcode(KeyEvent.KEYCODE_ESCAPE))
        assertEquals("backspace", KeyMap.androidKeyToQcode(KeyEvent.KEYCODE_DEL))
    }

    @Test
    fun unmappedKeysStayOut() {
        assertNull(KeyMap.androidKeyToQcode(KeyEvent.KEYCODE_VOLUME_UP))
        assertNull(KeyMap.androidKeyToQcode(KeyEvent.KEYCODE_BACK))
        assertNull(KeyMap.androidKeyToQcode(KeyEvent.KEYCODE_F12))   // the N70 has no F12
        assertNull(KeyMap.androidKeyToQcode(KeyEvent.KEYCODE_A))     // a phone keypad has no letters
        assertNull(KeyMap.androidKeyToQcode(KeyEvent.KEYCODE_SPACE))
    }

    @Test
    fun softKeyboardCoversTheN70Keys() {
        val qcodes = KEY_ROWS.flatten().map { it.qcode }.toSet()
        for (c in listOf(
            "f1", "f2", "f3", "f4", "f5", "f6", "f8", "f9", "f10", "f11",
            "kp_multiply", "ret", "backspace", "left", "up", "down", "right",
        )) {
            assertTrue("$c missing", c in qcodes)
        }
        for (c in '0'..'9') assertTrue("$c missing", c.toString() in qcodes)
        // esc is a host-keyboard alias for End (same matrix key), not a drawn key
        assertFalse("esc" in qcodes)
    }

    @Test
    fun modifierLatchesUntilTheNextKey() {
        val events = mutableListOf<Pair<String, Boolean>>()
        val keys = SoftKeyController { q, d -> events += q to d }
        val shift = SoftKey("Shift", qcode = "shift", kind = KeyKind.MODIFIER)
        val sel = SoftKey("Select", qcode = "ret")
        keys.press(shift)
        keys.release(shift)               // tap: latched down; the release itself does nothing
        keys.press(sel)
        keys.release(sel)                 // the key, then the latch lets go
        assertEquals(
            listOf("shift" to true, "ret" to true, "ret" to false, "shift" to false), events)
        keys.press(shift)
        keys.press(shift)                 // a second tap unlatches it
        assertEquals("shift" to false, events.last())
        assertFalse(keys.isLatched("shift"))
    }

    @Test
    fun capsLockIsAPulse() {
        val events = mutableListOf<Pair<String, Boolean>>()
        val keys = SoftKeyController { q, d -> events += q to d }
        val caps = SoftKey("Caps", qcode = "caps_lock", kind = KeyKind.CAPS)
        keys.press(caps)
        keys.release(caps)
        assertEquals(listOf("caps_lock" to true, "caps_lock" to false), events)
    }
}
