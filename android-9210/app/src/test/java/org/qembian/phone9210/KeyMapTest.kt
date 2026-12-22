package org.qembian.phone9210

import android.view.KeyEvent
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class KeyMapTest {
    @Test
    fun lettersDigitsAndPunctuation() {
        assertEquals("a", KeyMap.androidKeyToQcode(KeyEvent.KEYCODE_A))
        assertEquals("z", KeyMap.androidKeyToQcode(KeyEvent.KEYCODE_Z))
        assertEquals("5", KeyMap.androidKeyToQcode(KeyEvent.KEYCODE_5))
        assertEquals("spc", KeyMap.androidKeyToQcode(KeyEvent.KEYCODE_SPACE))
        assertEquals("ret", KeyMap.androidKeyToQcode(KeyEvent.KEYCODE_ENTER))
        assertEquals("backspace", KeyMap.androidKeyToQcode(KeyEvent.KEYCODE_DEL))
        assertEquals("comma", KeyMap.androidKeyToQcode(KeyEvent.KEYCODE_COMMA))
        assertEquals("slash", KeyMap.androidKeyToQcode(KeyEvent.KEYCODE_SLASH))
    }

    @Test
    fun functionAndModifierKeys() {
        assertEquals("f1", KeyMap.androidKeyToQcode(KeyEvent.KEYCODE_F1))
        assertEquals("f12", KeyMap.androidKeyToQcode(KeyEvent.KEYCODE_F12))
        assertEquals("shift", KeyMap.androidKeyToQcode(KeyEvent.KEYCODE_SHIFT_LEFT))
        assertEquals("ctrl", KeyMap.androidKeyToQcode(KeyEvent.KEYCODE_CTRL_RIGHT))
        assertEquals("alt", KeyMap.androidKeyToQcode(KeyEvent.KEYCODE_ALT_LEFT))
        assertEquals("caps_lock", KeyMap.androidKeyToQcode(KeyEvent.KEYCODE_CAPS_LOCK))
        assertEquals("esc", KeyMap.androidKeyToQcode(KeyEvent.KEYCODE_ESCAPE))
        assertEquals("up", KeyMap.androidKeyToQcode(KeyEvent.KEYCODE_DPAD_UP))
    }

    @Test
    fun unmappedKeysStayOut() {
        assertNull(KeyMap.androidKeyToQcode(KeyEvent.KEYCODE_VOLUME_UP))
        assertNull(KeyMap.androidKeyToQcode(KeyEvent.KEYCODE_BACK))
        assertNull(KeyMap.androidKeyToQcode(KeyEvent.KEYCODE_NUMPAD_5))
    }

    @Test
    fun softKeyboardCoversThe9210Keys() {
        val qcodes = (BUTTON_ROWS + KEY_ROWS).flatten().map { it.qcode }.toSet()
        for (c in listOf(
            "f1", "f2", "f3", "f4", "f5", "f6", "f7", "f8", "f9", "f10", "f11", "f12",
            "esc", "ret", "spc", "backspace", "tab", "shift", "ctrl", "alt", "caps_lock",
            "comma", "dot", "slash", "left", "up", "down", "right", "insert", "delete",
        )) {
            assertTrue("$c missing", c in qcodes)
        }
        for (c in 'a'..'z') assertTrue("$c missing", c.toString() in qcodes)
        for (c in '0'..'9') assertTrue("$c missing", c.toString() in qcodes)
    }

    @Test
    fun modifierLatchesUntilTheNextKey() {
        val events = mutableListOf<Pair<String, Boolean>>()
        val keys = SoftKeyController { q, d -> events += q to d }
        val shift = SoftKey("Shift", qcode = "shift", kind = KeyKind.MODIFIER)
        val a = SoftKey("A", qcode = "a")
        keys.press(shift)
        keys.release(shift)               // tap: latched down; the release itself does nothing
        keys.press(a)
        keys.release(a)                   // the key, then the latch lets go
        assertEquals(
            listOf("shift" to true, "a" to true, "a" to false, "shift" to false), events)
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
