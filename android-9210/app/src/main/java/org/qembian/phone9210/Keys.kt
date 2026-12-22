package org.qembian.phone9210

import android.view.KeyEvent

/** One key of the 9210's keyboards: what the drawn key says, the QEMU key code name it sends (the
 *  names nokia9210_keys.h's RAE3_KEYS uses, as QMP/input-send-event spells them: every literal here
 *  is checked against that header by tests/android9210_app_test.py), its width in drawing units,
 *  and how SoftKeyController treats it. */
enum class KeyKind { NORMAL, MODIFIER, CAPS }

data class SoftKey(val label: String, val qcode: String, val weight: Float = 1f, val kind: KeyKind = KeyKind.NORMAL)

/** The command buttons beside the screen (F1..F4 = Device0..3, F1 the top one, "OK" [V run]; Menu =
 *  F9, Help = F10) and the application keys (F5..F8, F11, F12, Insert, Delete = Desk, Telephone,
 *  Messaging, Internet, Contacts, Calendar, Office, Extras [I order beyond the first four]):
 *  the labels eka1/tools/ngage_phone.py's window uses for the same buttons. */
val BUTTON_ROWS: List<List<SoftKey>> = listOf(
    listOf(
        SoftKey("OK", qcode = "f1"), SoftKey("Cmd 2", qcode = "f2"), SoftKey("Cmd 3", qcode = "f3"),
        SoftKey("Cmd 4", qcode = "f4"), SoftKey("Menu", qcode = "f9"), SoftKey("Esc", qcode = "esc"),
        SoftKey("Help", qcode = "f10"), SoftKey("Enter", qcode = "ret", weight = 1.6f),
    ),
    listOf(
        SoftKey("Desk", qcode = "f5"), SoftKey("Telephone", qcode = "f6"), SoftKey("Messaging", qcode = "f7"),
        SoftKey("Internet", qcode = "f8"), SoftKey("Contacts", qcode = "f11"), SoftKey("Calendar", qcode = "f12"),
        SoftKey("Office", qcode = "insert"), SoftKey("Extras", qcode = "delete"),
    ),
)

/** The inner QWERTY keyboard: the digit row, the three letter rows, then Shift with the bottom
 *  letter row and Backspace, and Ctrl/Alt/Caps/space/tab/arrows. Shift, Ctrl and Alt latch in
 *  SoftKeyController; Caps is a pulse per tap. */
val KEY_ROWS: List<List<SoftKey>> = listOf(
    "1234567890".map { SoftKey(it.toString(), qcode = it.toString()) },
    "qwertyuiop".map { SoftKey(it.uppercaseChar().toString(), qcode = it.toString()) },
    "asdfghjkl".map { SoftKey(it.uppercaseChar().toString(), qcode = it.toString()) },
    listOf(SoftKey("Shift", qcode = "shift", weight = 1.5f, kind = KeyKind.MODIFIER)) +
        "zxcvbnm".map { SoftKey(it.uppercaseChar().toString(), qcode = it.toString()) } +
        listOf(
            SoftKey(",", qcode = "comma"), SoftKey(".", qcode = "dot"), SoftKey("/", qcode = "slash"),
            SoftKey("⌫", qcode = "backspace", weight = 1.5f),
        ),
    listOf(
        SoftKey("Ctrl", qcode = "ctrl", kind = KeyKind.MODIFIER),
        SoftKey("Alt", qcode = "alt", kind = KeyKind.MODIFIER),
        SoftKey("Caps", qcode = "caps_lock", kind = KeyKind.CAPS),
        SoftKey("Space", qcode = "spc", weight = 4f),
        SoftKey("Tab", qcode = "tab", weight = 1.4f),
        SoftKey("◀", qcode = "left"), SoftKey("▲", qcode = "up"),
        SoftKey("▼", qcode = "down"), SoftKey("▶", qcode = "right"),
    ),
)

/** Turns drawn-key press/release into the key events to send, the 9210's own way with modifiers:
 *  a tap on Shift/Ctrl/Alt holds that matrix key down (a second tap lets go) until the next
 *  ordinary key has been pressed and released; Caps Lock is a down/up pulse per tap and never
 *  held. Releasing a modifier key itself does nothing. [emit] sends one key event. */
class SoftKeyController(private val emit: (String, Boolean) -> Unit) {
    private val latched = mutableSetOf<String>()

    fun press(key: SoftKey) {
        when (key.kind) {
            KeyKind.CAPS -> {
                emit(key.qcode, true)
                emit(key.qcode, false)
            }
            KeyKind.MODIFIER -> if (latched.remove(key.qcode)) {
                emit(key.qcode, false)
            } else {
                latched.add(key.qcode)
                emit(key.qcode, true)
            }
            KeyKind.NORMAL -> emit(key.qcode, true)
        }
    }

    fun release(key: SoftKey) {
        if (key.kind != KeyKind.NORMAL) return
        emit(key.qcode, false)
        for (m in latched.toList()) {
            latched.remove(m)
            emit(m, false)
        }
    }

    /** Modifier keys a latch currently holds down (the keyboard view paints them pressed). */
    fun isLatched(qcode: String) = qcode in latched
}

/** A hardware (USB/Bluetooth) keyboard key to the QEMU key code name the 9210's table uses
 *  (nokia9210_keys.h), or null when the key is not the 9210's (volume, back, numpad digits):
 *  letters and digits by range, the rest by name. Key auto-repeat is the caller's concern
 *  (MainActivity forwards only the first down). */
object KeyMap {
    fun androidKeyToQcode(keyCode: Int): String? = when (keyCode) {
        in KeyEvent.KEYCODE_A..KeyEvent.KEYCODE_Z -> ('a' + (keyCode - KeyEvent.KEYCODE_A)).toString()
        in KeyEvent.KEYCODE_0..KeyEvent.KEYCODE_9 -> ('0' + (keyCode - KeyEvent.KEYCODE_0)).toString()
        in KeyEvent.KEYCODE_F1..KeyEvent.KEYCODE_F12 -> "f${keyCode - KeyEvent.KEYCODE_F1 + 1}"
        KeyEvent.KEYCODE_SPACE -> "spc"
        KeyEvent.KEYCODE_ENTER -> "ret"
        KeyEvent.KEYCODE_NUMPAD_ENTER -> "kp_enter"
        KeyEvent.KEYCODE_DEL -> "backspace"
        KeyEvent.KEYCODE_FORWARD_DEL -> "delete"
        KeyEvent.KEYCODE_ESCAPE -> "esc"
        KeyEvent.KEYCODE_TAB -> "tab"
        KeyEvent.KEYCODE_DPAD_UP -> "up"
        KeyEvent.KEYCODE_DPAD_DOWN -> "down"
        KeyEvent.KEYCODE_DPAD_LEFT -> "left"
        KeyEvent.KEYCODE_DPAD_RIGHT -> "right"
        KeyEvent.KEYCODE_SHIFT_LEFT, KeyEvent.KEYCODE_SHIFT_RIGHT -> "shift"
        KeyEvent.KEYCODE_CTRL_LEFT, KeyEvent.KEYCODE_CTRL_RIGHT -> "ctrl"
        KeyEvent.KEYCODE_ALT_LEFT, KeyEvent.KEYCODE_ALT_RIGHT -> "alt"
        KeyEvent.KEYCODE_CAPS_LOCK -> "caps_lock"
        KeyEvent.KEYCODE_COMMA -> "comma"
        KeyEvent.KEYCODE_PERIOD -> "dot"
        KeyEvent.KEYCODE_SLASH -> "slash"
        KeyEvent.KEYCODE_MENU -> "menu"
        KeyEvent.KEYCODE_INSERT -> "insert"
        else -> null
    }
}
